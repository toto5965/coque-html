(function () {
  if (window.__coqueHook || !window.AndroidBridge) return;
  window.__coqueHook = true;
  var CH = 3 * 1024 * 1024;

  // Enregistrement des fichiers « téléchargés » (blob: / data:) dans le dossier AppsHTML/Enregistrements
  function saveBlob(name, blob) {
    var token = AndroidBridge.beginSave(name || 'fichier');
    var pos = 0;
    function next() {
      if (pos >= blob.size) { AndroidBridge.endSave(token); return; }
      var fr = new FileReader();
      fr.onload = function () {
        var s = String(fr.result || ''), i = s.indexOf(',');
        AndroidBridge.appendSave(token, i >= 0 ? s.slice(i + 1) : '');
        pos += CH; next();
      };
      fr.onerror = function () { AndroidBridge.endSave(token); };
      fr.readAsDataURL(blob.slice(pos, pos + CH));
    }
    next();
  }
  var origClick = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function () {
    var h = this.href || '';
    if (this.hasAttribute('download') && (h.indexOf('blob:') === 0 || h.indexOf('data:') === 0)) {
      var nm = this.getAttribute('download') || 'fichier';
      fetch(h).then(function (r) { return r.blob(); }).then(function (b) { saveBlob(nm, b); });
      return;
    }
    return origClick.apply(this, arguments);
  };

  // Impression : boîte d'impression d'Android (permet aussi « Enregistrer au format PDF »)
  window.print = function () { AndroidBridge.print(); };


  // Visionneuse PDF : la WebView n'affiche pas les PDF. CoquePdf.open(source) -> Promise<doc>
  //   source = ArrayBuffer, Uint8Array, Blob ou adresse (URL). doc = { n, size(i) -> {w,h}, page(i, largeurPx) -> Promise<dataURL>, close() }
  function toBlob(src) {
    if (src instanceof Blob) return Promise.resolve(src);
    if (src instanceof ArrayBuffer || ArrayBuffer.isView(src)) return Promise.resolve(new Blob([src]));
    return fetch(String(src)).then(function (r) { return r.blob(); });
  }
  function readChunk(blob, pos) {
    return new Promise(function (ok, ko) {
      var fr = new FileReader();
      fr.onload = function () { var s = String(fr.result || ''), i = s.indexOf(','); ok(i >= 0 ? s.slice(i + 1) : ''); };
      fr.onerror = function () { ko(fr.error); };
      fr.readAsDataURL(blob.slice(pos, pos + CH));
    });
  }
  window.CoquePdf = {
    open: function (src) {
      return toBlob(src).then(function (blob) {
        var id = AndroidBridge.pdfBegin();
        if (!id) throw new Error('PDF : fichier temporaire impossible');
        var pos = 0;
        function next() {
          if (pos >= blob.size) return Promise.resolve();
          return readChunk(blob, pos).then(function (b64) { AndroidBridge.pdfAppend(id, b64); pos += CH; return next(); });
        }
        return next().then(function () {
          var n = AndroidBridge.pdfOpen(id);
          if (n < 0) { AndroidBridge.pdfClose(id); throw new Error('PDF illisible (fichier protégé ou endommagé)'); }
          var sizes = {};
          return {
            n: n,
            size: function (i) {
              if (!sizes[i]) { var t = String(AndroidBridge.pdfSize(id, i)).split(','); sizes[i] = { w: +t[0] || 595, h: +t[1] || 842 }; }
              return sizes[i];
            },
            page: function (i, w) {
              return new Promise(function (ok, ko) {
                setTimeout(function () {
                  var b = AndroidBridge.pdfPage(id, i, Math.round(w));
                  b ? ok('data:image/jpeg;base64,' + b) : ko(new Error('page ' + (i + 1)));
                }, 0);
              });
            },
            close: function () { AndroidBridge.pdfClose(id); }
          };
        });
      });
    }
  };

  // L'application occupe déjà tout l'écran : pas de bouton « plein écran » dans les pages
  try { Element.prototype.requestFullscreen = undefined; Element.prototype.webkitRequestFullscreen = undefined; } catch (e) {}
})();

// ======================================================================================
// USB-série : émulation de navigator.serial (Web Serial) au-dessus du pont Java AndroidSerial.
// Les pages écrites pour Chrome (requestPort, getPorts, open, readable, writable, setSignals,
// événements connect / disconnect) fonctionnent sans modification.
// ======================================================================================
(function () {
  if (!window.AndroidSerial || window.__coqueSerial) return;
  window.__coqueSerial = true;
  var AS = window.AndroidSerial;
  var ports = {};          // identifiant Android -> SerialPort
  var pending = {};        // réponses attendues du côté Java
  var seq = 0;
  var serial = new EventTarget();
  var stats = window.__serStats = { rx: 0, dropped: 0 };   // consultables par la page (octets reçus / écartés par le pont)

  function dom(name, msg) { return new DOMException(msg, name); }
  function b64ToU8(s) {
    var bin = atob(s), n = bin.length, u = new Uint8Array(n);
    for (var i = 0; i < n; i++) u[i] = bin.charCodeAt(i);
    return u;
  }
  function u8ToB64(u) {
    var out = '', S = 0x8000;
    for (var i = 0; i < u.length; i += S) out += String.fromCharCode.apply(null, u.subarray(i, i + S));
    return btoa(out);
  }
  function toU8(c) {
    if (c instanceof Uint8Array) return c;
    if (ArrayBuffer.isView(c)) return new Uint8Array(c.buffer, c.byteOffset, c.byteLength);
    if (c instanceof ArrayBuffer) return new Uint8Array(c);
    throw new TypeError('Le contenu à écrire doit être un ArrayBuffer ou une vue (Uint8Array...).');
  }

  class SerialPort extends EventTarget {
    constructor(info) {
      super();
      this._id = info.id;
      this._vid = info.vid;
      this._pid = info.pid;
      this._open = false;
      this._opening = false;
      this._ctrl = null;
      this._dtr = false;
      this._rts = false;
      this.readable = null;
      this.writable = null;
    }
    getInfo() { return { usbVendorId: this._vid, usbProductId: this._pid }; }

    open(o) {
      var self = this;
      o = o || {};
      if (self._open || self._opening) return Promise.reject(dom('InvalidStateError', 'The port is already open.'));
      if (!o.baudRate) return Promise.reject(new TypeError("Failed to execute 'open' on 'SerialPort': required member baudRate is undefined."));
      self._opening = true;
      return new Promise(function (ok, ko) {
        var req = ++seq;
        pending[req] = function (msg) {
          self._opening = false;
          if (msg) return ko(dom('NetworkError', msg));
          self._start();
          ok();
        };
        AS.open(req, self._id, o.baudRate | 0, o.dataBits || 8, o.stopBits || 1, o.parity || 'none', o.flowControl || 'none');
      });
    }

    _start() {
      var self = this;
      self._open = true;
      self._dtr = false;
      self._rts = false;
      self.readable = new ReadableStream({
        start: function (c) { self._ctrl = c; },
        cancel: function () { self._ctrl = null; self.readable = null; }   // comme Chrome : le flux annulé disparaît
      });
      self.writable = new WritableStream({
        write: function (chunk) {
          var b64;
          try { b64 = u8ToB64(toU8(chunk)); } catch (e) { return Promise.reject(e); }
          return new Promise(function (ok, ko) {
            setTimeout(function () {
              var m = AS.write(self._id, b64);
              if (m) ko(dom('NetworkError', m)); else ok();
            }, 0);
          });
        }
      });
    }

    setSignals(s) {
      s = s || {};
      if (!this._open) return Promise.reject(dom('InvalidStateError', 'The port is not open.'));
      if ('dataTerminalReady' in s) this._dtr = !!s.dataTerminalReady;
      if ('requestToSend' in s) this._rts = !!s.requestToSend;
      var m = AS.signals(this._id, this._dtr, this._rts);
      return m ? Promise.reject(dom('NetworkError', m)) : Promise.resolve();
    }
    getSignals() {
      return Promise.resolve({ clearToSend: false, dataCarrierDetect: false, dataSetReady: false, ringIndicator: false });
    }

    close() {
      var self = this;
      if (!self._open) return Promise.resolve();
      self._open = false;
      if (self._ctrl) { try { self._ctrl.close(); } catch (e) {} self._ctrl = null; }
      self.readable = null;
      self.writable = null;
      AS.close(self._id);
      return Promise.resolve();
    }
    forget() { delete ports[this._id]; return Promise.resolve(); }

    // port perdu (carte débranchée ou erreur USB)
    _lost(msg) {
      if (!this._open) return;
      this._open = false;
      if (this._ctrl) { try { this._ctrl.error(dom('NetworkError', msg || 'The device has been lost.')); } catch (e) {} this._ctrl = null; }
      this.readable = null;
      this.writable = null;
    }
  }

  function getPort(info) { return ports[info.id] || (ports[info.id] = new SerialPort(info)); }

  // comme Chrome : e.target = le port, aussi bien sur navigator.serial que sur le port lui-même
  function fire(type, port) {
    var ev = new Event(type);
    try { Object.defineProperty(ev, 'target', { value: port }); } catch (e) {}
    ev.port = port;
    serial.dispatchEvent(ev);
    port.dispatchEvent(new Event(type));
  }

  // appelé par le code Java
  window.__ser = {
    picked: function (req, info) { var f = pending[req]; delete pending[req]; if (f) f(info); },
    opened: function (req, msg) { var f = pending[req]; delete pending[req]; if (f) f(msg); },
    rx: function (id, b64, dropped) {
      var p = ports[id];
      if (dropped > stats.dropped) stats.dropped = dropped;
      if (p && p._ctrl) {
        try { var u = b64ToU8(b64); stats.rx += u.length; p._ctrl.enqueue(u); } catch (e) {}
      }
      // accusé de réception : le pont n'envoie la suite qu'après (contrôle de flux). Le délai 0 laisse d'abord la page traiter ce qu'elle vient de recevoir.
      setTimeout(function () { try { AS.ack(id); } catch (e) {} }, 0);
    },
    lost: function (id, msg) { var p = ports[id]; if (p) p._lost(msg); },
    attached: function (info) { var p = getPort(info); fire('connect', p); },
    detached: function (id) {
      var p = ports[id];
      if (!p) return;
      p._lost('The device has been lost.');
      delete ports[id];
      fire('disconnect', p);
    }
  };

  serial.getPorts = function () {
    var arr = [];
    try { arr = JSON.parse(AS.list()); } catch (e) {}
    return Promise.resolve(arr.map(getPort));
  };
  serial.requestPort = function () {
    return new Promise(function (ok, ko) {
      var req = ++seq;
      pending[req] = function (info) {
        if (info) ok(getPort(info)); else ko(dom('NotFoundError', 'No port selected by the user.'));
      };
      AS.request(req);
    });
  };

  Object.defineProperty(navigator, 'serial', { value: serial, configurable: true });
  window.SerialPort = SerialPort;
})();
