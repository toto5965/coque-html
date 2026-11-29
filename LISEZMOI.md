# Coque HTML v2.0 — hors ligne + USB-série

## Ce qui a changé par rapport à la v1.1
**100 % hors ligne**
- Permission `INTERNET` supprimée du manifeste.
- WebView : réseau bloqué (`setBlockNetworkLoads`), requêtes http/https/ws refusées, liens externes refusés (plus d'ouverture dans le navigateur).
- Débogage WebView désactivé (`MainActivity.setupWebView`, passer à `true` seulement pour déboguer).

**USB-série (nouveau)**
- `SerialBridge.java` : accès USB Host (bibliothèque usb-serial-for-android 3.8.1).
- `hook.js` : émulation de `navigator.serial`. Les pages écrites pour Chrome fonctionnent sans modification.
- Manifeste : `usb.host` + filtre `USB_DEVICE_ATTACHED` (`res/xml/device_filter.xml`).
- `gradle.properties` : `android.useAndroidX=true` (nécessaire à la bibliothèque).

**Flux rapide (v2.1)**
- Le pont USB envoie à la page un paquet à la fois et attend son accusé de réception ; si la page est lente, les données
  patientent côté Java (1 Mo maximum, les plus anciennes sont écartées au-delà) au lieu de saturer la WebView.
- La page adapte sa cadence d'affichage au temps de calcul (acquisition continue et terminal).

## Compilation
Ouvrir le dossier dans Android Studio (ou `gradle assembleRelease`). La bibliothèque USB-série est téléchargée
depuis JitPack **à la compilation uniquement** (PC avec Internet). L'APK obtenu n'a aucun accès réseau.

## Sur la tablette
1. Dossier `AppsHTML` (à la racine du stockage) :
   - `moniteur-serie_V1_30.html` (version modifiée fournie)
   - `lib/xlsx.full.min.js` : à télécharger une fois sur un PC depuis
     https://cdnjs.cloudflare.com/ajax/libs/xlsx/0.18.5/xlsx.full.min.js (export Excel uniquement).
     La page tente d'abord le CDN (toujours refusé dans la coque, donc instantané), puis prend ce fichier local.
2. Brancher l'ESP32-S2 (câble OTG / USB-C). Android propose d'ouvrir « Appli HTML » : cocher
   « Toujours ouvrir » pour mémoriser l'autorisation USB (sinon la demande revient à chaque rebranchement).
3. Dans le moniteur : « Connecter » (une seule carte = pas de sélecteur).

## À tester sur votre matériel
- Reset par DTR/RTS (bouton « Reset » de l'appli) : sur l'USB natif de l'ESP32-S2, le comportement dépend du firmware.
- Débit élevé en continu : les octets sont regroupés toutes les ~12 ms avant envoi à la page.
- Alimentation : vérifier que la tablette alimente correctement la carte (hub USB alimenté sinon).
