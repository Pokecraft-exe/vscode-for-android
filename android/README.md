# VS Code pour Android (tablettes)

Ce dossier contient l'application Android native de VS Code, pensée pour les tablettes
(et utilisable sur téléphone, Chromebook, Samsung DeX…). Elle se compile **depuis un PC**
(Linux, macOS, WSL2) **ou directement sur Android avec Termux**.

## Principe

L'application embarque tout ce qu'il faut pour fonctionner **hors ligne, sans Termux ni
serveur distant** :

> Termux ne sert qu'à **compiler** l'APK sur la tablette. À l'exécution, l'application n'a besoin ni
> de Termux ni d'aucune autre application : Node.js, bash, git, ssh, termux-exec (une bibliothèque)
> et le serveur VS Code sont dans l'APK, relogés dans `/data/data/io.vsdroid`.

```
APK
 └─ assets/bootstrap.zip            extrait au premier lancement dans /data/data/io.vsdroid/files
     ├─ usr/                        $PREFIX : Node.js, bash, git, ssh, coreutils… (paquets Termux)
     └─ usr/opt/vscode-server/      le serveur VS Code de ce dépôt (cible gulp vscode-reh-web-android-*)
```

1. Au premier lancement, l'application extrait le préfixe Unix et le serveur VS Code.
2. Un service de premier plan lance le serveur (`node out/server-main.js`) sur
   `127.0.0.1:18765`, protégé par un jeton de connexion aléatoire.
3. L'interface VS Code (le « workbench » web de ce dépôt) s'affiche en plein écran dans une
   WebView, avec une intégration tablette.

### Fonctionnalités conservées

Comme le serveur VS Code tourne sur l'appareil, on garde quasiment tout VS Code :

| Fonctionnalité | Statut |
| --- | --- |
| Éditeur, IntelliSense, recherche (ripgrep), multi-curseurs, thèmes, paramètres | ✅ |
| Terminal intégré (bash, node-pty) | ✅ |
| Git intégré (git du préfixe), SSH | ✅ |
| Extensions (hôte d'extensions Node.js + galerie [Open VSX](https://open-vsx.org)) | ✅ (*) |
| Webviews (aperçu Markdown, extensions) — servies localement, hors ligne | ✅ |
| Débogage Node.js (js-debug), tâches, npm | ✅ |
| Presse-papiers (lecture/écriture), téléchargements, envoi de fichiers | ✅ (pont natif) |
| Accès au stockage partagé (`~/storage` → `/sdcard`) | ✅ (permission demandée) |

(*) Les extensions purement JavaScript/WebAssembly fonctionnent. Celles qui embarquent des
binaires Linux glibc (certains serveurs de langage) peuvent ne pas fonctionner : on peut
souvent installer l'outil équivalent via les paquets Termux (voir `VSDROID_EXTRA_PACKAGES`).

### Intégration tablette

- Interface « bureau » complète (user-agent tablette sans `Mobile`), redimensionnable en
  multi-fenêtres / DeX / ChromeOS, pas de recréation de la vue lors des rotations.
- **Barre de touches** au-dessus du clavier virtuel (comme Termux) : `ESC`, `TAB`,
  `CTRL`/`ALT`/`SHIFT` collants (un appui = touche suivante, double appui = verrouillé, et ils
  s'appliquent aussi aux lettres du clavier virtuel : `CTRL` puis `s` = enregistrer), flèches
  avec répétition, `HOME`/`END`/`PGUP`/`PGDN`/`DEL`, palette de commandes (`⌘`), ouverture
  rapide (`📄`), terminal (`>_`), plein écran (`⛶`), masquer le clavier (`⌨`).
  Elle se masque automatiquement avec un clavier physique.
- **Clavier virtuel** : réglage `android.virtualKeyboard` de VS Code (section « Android ») :
  `auto` (par défaut) le masque tant qu'un clavier physique est connecté, `never` ne l'affiche
  jamais, `always` laisse Android décider.
- **Disposition du clavier physique** : les raccourcis sont reconnus par touche, quelle que soit
  la disposition (AZERTY…). `keyboard.layout` et `keyboard.dispatch` ne sont que des valeurs par
  défaut : un choix dans les réglages de l'utilisateur est conservé.
- Clavier physique et souris/trackpad : raccourcis VS Code, clic droit, survol, défilement.
- Bouton retour = `Échap` (ferme menus, widgets…), deux fois pour quitter. `F11` = plein écran.
- Le serveur continue de tourner en arrière-plan (notification avec bouton *Arrêter*).
- Les liens externes et les autres serveurs locaux (`localhost:3000`…) s'ouvrent dans le navigateur.

### VS Code comme module Termux (recommandé avec le Termux de GitHub)

Compilé dans le Termux **de GitHub** (comme Termux:API, Termux:Boot…), VS Code devient un **module
Termux** : il partage l'utilisateur Android de Termux (`sharedUserId="com.termux"`) et est signé avec
la clé publique des versions GitHub de Termux. Il utilise alors Termux **directement**, sans SSH et
sans que Termux soit ouvert :

- terminal : le bash de Termux, avec ses paquets (`pkg install …`) et son environnement ;
- git : le git de Termux (`pkg install git`) ;
- projets : `~/.vsworkspaces` **dans Termux** (un vrai dossier Linux : liens symboliques, droits
  d'exécution, npm/pnpm fonctionnent).

C'est automatique quand on compile dans Termux, sauf si Termux vient de F-Droid ou de Google Play
(`TERMUX_APK_RELEASE`) ; le build indique son choix. Sinon
`make TERMUX_MODULE=1` (ou `./build.sh --termux-module apk`). L'APK s'appelle `…-termux.apk`.
Avant la première installation d'un APK module, **désinstallez** VS Code s'il était installé sans
cette option (Android ne laisse pas une application déjà installée rejoindre l'utilisateur de
Termux). Le Termux de F-Droid ou de Google Play, signé avec une autre clé, ne peut pas avoir ce
module : VS Code utilise alors la méthode SSH ci-dessous.

### Projets (`VSWorkspaces`) et terminal dans Termux

Les projets sont dans **`/storage/emulated/0/VSWorkspaces`** (dossier « VSWorkspaces » du stockage
interne, visible aussi dans le gestionnaire de fichiers) : c'est le seul endroit accessible à la fois
par VS Code et par Termux, Android isolant les fichiers privés de chaque application. Dans les deux,
**`~/.vsworkspaces`** est un lien vers ce dossier. VS Code l'ouvre par défaut (une fois l'« accès à
tous les fichiers » accordé ; sinon `~/projects`, privé à l'application).

Le terminal de VS Code s'ouvre par défaut dans **Termux** (profil « Termux »), avec ses paquets
(`pkg install …`), dans `~/.vsworkspaces/<projet>` quand le projet est dans `VSWorkspaces`. Deux
applications Android ne peuvent pas exécuter les programmes l'une de l'autre : le terminal s'y
connecte en SSH, sur le serveur SSH de Termux limité à l'appareil (`127.0.0.1:8022`), avec une clé
créée par l'application.

- Si Termux n'est pas installé, l'application propose de l'installer (F-Droid).
- Au premier lancement avec Termux, l'application copie une commande à coller **une fois** dans
  Termux (bouton « Copier et ouvrir Termux ») : elle installe `openssh`, autorise la clé de VS Code,
  donne à Termux l'accès au stockage (`termux-setup-storage`), crée `~/.vsworkspaces` et active
  `allow-external-apps`. Ensuite, l'application démarre elle-même le serveur SSH de Termux à chaque
  lancement (autorisation « Exécuter des commandes dans Termux » à accepter).
- Si Termux n'est pas joignable, le terminal utilise le bash local de VS Code (profil « bash »).
- **Git** : VS Code utilise le git de Termux (`pkg install git`, fait par la commande de configuration)
  pour les dépôts de `VSWorkspaces`, à travers une connexion SSH partagée (quelques dizaines de ms par
  appel) ; ailleurs, ou si Termux n'est pas joignable, le git inclus dans l'application. C'est un
  script de l'APK (`lib/<abi>/libtermuxgit.so`, voir [`runtime/termux-git.sh`](runtime/termux-git.sh)),
  réglé dans `git.path` à chaque lancement.
- **Nouvelle fenêtre** (Fichier > Nouvelle fenêtre, ouvrir un dossier dans une nouvelle fenêtre) :
  une vraie fenêtre Android, à côté en écran partagé ou en fenêtre séparée dans DeX, reliée au même
  serveur. Retour deux fois ferme cette fenêtre seulement.
- **Outils de développement** : « Developer: Toggle Developer Tools » (palette de commandes) affiche
  [Eruda](https://github.com/liriliri/eruda) dans la page de VS Code (console, éléments, réseau,
  stockage). Les webviews (extensions) s'inspectent avec Chrome depuis un ordinateur
  (`chrome://inspect`, débogage USB ou sans fil).
- **Fermer VS Code** : deux appuis sur retour demandent s'il faut quitter (le serveur s'arrête) ou
  garder VS Code ouvert en arrière-plan. Une fenêtre fermée ou retirée des applications récentes
  laisse tourner le serveur, qui s'arrête depuis sa notification.
- **Ouvrir avec VS Code** : tout fichier ou dossier d'un gestionnaire de fichiers. Un dossier devient
  l'espace de travail ; un fichier s'ouvre dans un nouvel onglet de la fenêtre actuelle, sans recharger VS Code. Si le serveur ne peut pas
  lire le fichier à sa place, il ouvre une copie, réécrite dans l'original à chaque enregistrement
  quand l'application d'origine le permet (voir `FileOpener.java`).
- **C/C++** : complétion et diagnostics avec l'extension **clangd** (Open VSX,
  `llvm-vs-code-extensions.vscode-clangd`) et le clangd de Termux (`pkg install clang`, en mode
  module Termux). `clangd.path` pointe vers un script de l'APK (`lib/<abi>/libtermuxclangd.so`, voir
  [`runtime/termux-clangd.sh`](runtime/termux-clangd.sh)). L'extension C/C++ de Microsoft ne
  fonctionne pas sur Android. Pour un projet avec makefile : `pkg install bear` puis `bear -- make`
  génère `compile_commands.json`.
- Les programmes inclus (bash, git, ssh…) sont lancés avec `/system/bin/linker64`, qu'Android autorise
  toujours, au lieu d'être exécutés directement (interdit depuis Android 10).

**Connexion GitHub (et Copilot)** : cette version libre de VS Code n'a pas le secret client de
Microsoft nécessaire à la connexion par redirection du navigateur. L'application fait donc tourner
l'extension de connexion GitHub sur le serveur, où elle utilise la connexion par **code** : VS Code
affiche un code (« Copy & Continue to GitHub »), le copie et ouvre github.com/login/device dans le
navigateur, où il suffit de le coller.

Limites du stockage partagé d'Android (FUSE) : ni liens symboliques ni droits d'exécution. Lancez les
scripts avec leur interpréteur (`bash ./build.sh`), installez les dépendances npm avec
`npm install --no-bin-links` (pnpm, qui repose sur des liens, ne fonctionne pas ici), et git est
configuré avec `core.fileMode = false` et `core.symlinks = false` dans VS Code.

## Compiler

### Compilation reprenable (recommandé)

```bash
cd android
make            # relancez « make » après une erreur : les étapes terminées ne sont pas refaites
make status     # étapes terminées
```

Sur tablette, une étape peut échouer faute de mémoire : il suffit de relancer `make`, qui reprend
à l'étape qui a échoué. L'étape `server` est découpée en trois phases (extensions, bundle esbuild,
empaquetage) pour ne pas tout refaire. `make redo-<étape>` refait une étape et les suivantes,
`make assume-<étape>` marque comme faites les étapes jusqu'à `<étape>` (par exemple après les avoir
faites avec `build.sh`), `make MINIFY=0` construit un serveur non minifié (moins de mémoire).
Relancer ne suffit pas si une seule phase demande plus de mémoire que la tablette n'en a : dans ce
cas, fermez les autres applications, ou utilisez `MINIFY=0`.

### Avec build.sh

Toutes les étapes passent par un seul script, identique sur PC et sur Termux :

```bash
./android/build.sh --arch arm64 all
```

L'APK est produit dans `.build/android/out/`. Les étapes peuvent être lancées séparément
(elles sont incrémentales et dans cet ordre) :

| Étape | Rôle |
| --- | --- |
| `sdk` | PC : installe le SDK Android (build-tools, plateforme, NDK). Termux : installe les paquets de build |
| `deps` | `pnpm install` du dépôt |
| `prefix` | Télécharge Node.js, bash, git… (paquets Termux) et les reloge pour l'application |
| `modules` | Compile les modules natifs du serveur (node-pty, spdlog, @parcel/watcher, sqlite3…) pour Android, alignés sur 16 Ko (Android 15+) |
| `server` | Compile le serveur VS Code + client web, en trois phases lançables séparément : `server-extensions`, `server-bundle`, `server-package` |
| `bootstrap` | Assemble `bootstrap-<arch>.zip` (préfixe + serveur) |
| `apk` | Construit l'APK **sans Gradle** : aapt2 → javac → d8 → zip → zipalign → apksigner ([`scripts/build-apk.sh`](scripts/build-apk.sh)) |

Options : `--arch arm64|x64` (x64 pour l'émulateur / certains Chromebooks), `--debug` (APK de
débogage, WebView inspectable via `chrome://inspect`), `--no-minify` (serveur non minifié, plus
rapide à compiler), `--gradle` (construit l'APK avec Gradle au lieu de `build-apk.sh`).

Dans Termux, **les outils manquants sont installés automatiquement** avec `pkg` (JDK, aapt2, d8,
apksigner, zipalign, clang, make, python…). `android.jar` (API 34) est téléchargé une seule fois
depuis dl.google.com après acceptation de la licence du SDK Android
(`ACCEPT_ANDROID_SDK_LICENSE=1` pour ne pas être interrogé, ou `ANDROID_JAR=…` pour fournir le vôtre).

L'APK est signé avec `~/.android/debug.keystore` (créé au premier lancement, c'est aussi la clé de
débogage de Gradle) : **gardez-le** pour pouvoir installer les mises à jour par-dessus. Dans Termux,
l'APK est copié dans *Téléchargements* (après `termux-setup-storage`).

Pour reconstruire seulement l'APK (par exemple après une modification du code Java) :

```bash
./android/scripts/build-apk.sh            # ou : ./android/build.sh apk
```

### Depuis un PC (Linux, macOS, WSL2)

Prérequis : Node.js de la version de [`.nvmrc`](../.nvmrc), Python 3, un compilateur C/C++
(pour les dépendances du dépôt), un JDK 17+, `curl`, `zip`, `unzip`, `tar` avec xz, ~20 Go libres.
L'étape `sdk` installe build-tools 34, la plateforme 34 et le NDK ; `build-apk.sh` prend les outils
dans `$ANDROID_HOME/build-tools` (ou dans le `PATH`).

```bash
export ANDROID_HOME=~/Android/Sdk          # facultatif (valeur par défaut)
./android/build.sh --arch arm64 all
adb install -r .build/android/out/app-release.apk
```

Les modules natifs sont compilés de façon croisée avec le NDK Android (installé par l'étape
`sdk`, ou indiqué par `ANDROID_NDK_HOME`), contre les en-têtes de la version exacte de Node.js
embarquée.

### Sur Android avec Termux

Installez [Termux](https://f-droid.org/packages/com.termux/) (F-Droid ou GitHub, pas Google
Play), puis :

```bash
pkg install git
git clone <url-de-ce-dépôt> vscode-for-android && cd vscode-for-android
termux-setup-storage
./android/build.sh all
```

Dans Termux, l'architecture de l'appareil est choisie par défaut, les modules natifs sont
compilés nativement avec `clang`, et l'APK est construit sans Gradle, Android Studio ni NDK.
Les modules natifs de l'application de bureau (Electron) ne sont pas compilés : ils ne servent
pas au serveur. Comptez plusieurs Go de RAM (8 Go conseillés) et de la patience pour l'étape
`server` sur tablette.

En cas d'échec, relancez simplement la même commande : les étapes déjà faites sont reprises.
Android interdit les liens durs dans les données des applications : dans Termux, le script force
pnpm à copier les paquets (`package-import-method=copy`) au lieu de les lier, ce qui prend plus
de place et de temps.

L'étape `server` télécharge les extensions intégrées (js-debug…) via l'API GitHub, limitée à
60 requêtes par heure sans authentification. En cas d'erreur `403 (you may be rate limited)`,
attendez ou fournissez un jeton (sans aucune permission particulière) :
`GITHUB_TOKEN=<jeton> ./android/build.sh server bootstrap apk`.

La compilation utilise beaucoup de mémoire. Dans Termux, TypeScript 6 remplace TypeScript 7
(dont le binaire natif est tué par Android) et chaque compilation peut utiliser jusqu'à 4 Go
(`VSCODE_BUILD_TSC_MEMORY=<Mo>` pour changer cette limite) ; les autres processus Node.js du
build (dont esbuild) sont limités à 6 Go (`VSDROID_NODE_MEMORY=<Mo>`). Fermez les autres applications pendant
l'étape `server`, ou utilisez `--no-minify`.

### Signature

Sans configuration, l'APK *release* est signé avec la clé de débogage. Pour votre propre clé,
créez `android/keystore.properties` (ignoré par git) :

```properties
storeFile=/chemin/vers/ma-cle.jks
storePassword=…
keyAlias=…
keyPassword=…
```

### Paquets supplémentaires

La liste des paquets du préfixe est dans [`vsdroid.properties`](vsdroid.properties). Pour en
ajouter (Python, clang, make, Go, Rust…) :

```bash
VSDROID_EXTRA_PACKAGES="python clang make golang rust" ./android/build.sh prefix bootstrap apk
```

## Détails techniques

- **Exécution des programmes (`targetSdk 34`)** : depuis Android 10, une application récente ne
  peut plus exécuter les fichiers de son répertoire de données. Node.js (le serveur, qui se relance
  avec `process.execPath`) et ripgrep (binaire statique) sont donc livrés dans l'APK comme
  bibliothèques natives (`lib/<abi>/libnode.so`, `librg.so`), qu'Android autorise à exécuter ; à leur
  place dans le préfixe, l'application écrit un petit script qui les lance. Les autres programmes
  (bash, git, ssh…) sont lancés par [termux-exec](https://github.com/termux/termux-exec-package)
  via l'éditeur de liens du système (`/system/bin/linker64 <programme>`). Cibler une version récente
  d'Android évite le blocage de Play Protect (« Appli non sécurisée bloquée »).
- **Pourquoi `io.vsdroid` ?** Les paquets Termux contiennent le chemin
  `/data/data/com.termux/files/usr` compilé en dur. L'identifiant d'application a exactement la
  même longueur que `com.termux`, ce qui permet de remplacer ce chemin *sur place* dans tous les
  fichiers (y compris les binaires) sans recompiler les paquets
  (voir [`scripts/fetch-termux-packages.mjs`](scripts/fetch-termux-packages.mjs)).
  Si vous changez `applicationId`, gardez 10 caractères. Pour la même raison, l'application ne
  fonctionne que pour l'utilisateur principal de l'appareil (pas dans un profil professionnel).
- **Android vu comme Linux** : sous Android, `process.platform` vaut `android`.
  [`src/vs/base/common/platform.ts`](../src/vs/base/common/platform.ts) le traite comme Linux
  (profils de terminal, chemins, raccourcis…). ripgrep utilise les binaires Linux statiques de
  `@vscode/ripgrep-universal`.
- **Webviews hors ligne** : le workbench charge les webviews depuis
  `https://<hash>.vscode-cdn.net/…`. L'application intercepte ces requêtes (y compris celles du
  service worker) et sert les fichiers du serveur local : chaque webview garde son origine isolée
  et tout fonctionne sans réseau.
- **Paramètres** : les paramètres utilisateur sont stockés dans la WebView (origine fixe
  `http://127.0.0.1:18765`). Des valeurs par défaut adaptées à la tablette sont écrites dans les
  paramètres « machine » du serveur (`~/.vscode-server/data/Machine/settings.json`).
- **Mises à jour** : à chaque nouvelle version, `usr/` est remplacé ; `home/` (projets,
  extensions, paramètres, `~/.npm-global`) est conservé.
- **Aucune dépendance AndroidX** : l'application n'utilise que les API du framework Android, ce qui
  permet de la construire sans Gradle (`build-apk.sh`). Le pont natif passe par un `MessagePort`
  envoyé avec `postWebMessage`, qui ne le délivre qu'à l'origine du serveur local.
- **Journaux** : `files/server.log` (bouton *Journaux* de l'écran d'erreur) et `adb logcat -s VsDroid*`.

### Arborescence

```
android/
├── build.sh                     script de compilation (PC + Termux)
├── vsdroid.properties           identifiant, dépôt et paquets Termux
├── product.android.json         surcharges de product.json (Open VSX…)
├── scripts/
│   ├── common.sh                  journalisation, détection Termux, installation auto des outils
│   ├── build-apk.sh               APK sans Gradle (aapt2, javac, d8, zipalign, apksigner)
│   ├── fetch-termux-packages.mjs  préfixe Unix (paquets Termux relogés)
│   └── make-bootstrap.mjs         archive bootstrap.zip (ZIP64)
└── app/src/main/
    ├── java/io/vsdroid/
    │   ├── MainActivity.java      WebView, intégration tablette
    │   ├── ServerService.java     service de premier plan du serveur
    │   ├── BootstrapInstaller.java extraction du préfixe et du serveur
    │   ├── VsDroid.java           chemins et environnement
    │   ├── VsWebView.java         modificateurs collants sur le clavier virtuel
    │   ├── ExtraKeysView.java     barre de touches
    │   ├── WebBridge.java         presse-papiers, téléchargements (WebMessagePort)
    │   └── WebviewContent.java    webviews hors ligne
    └── assets/vsdroid-bridge.js   côté page du pont natif
```

Les modifications hors de ce dossier sont limitées à la cible de build Android du serveur
([`build/gulpfile.reh.ts`](../build/gulpfile.reh.ts), [`build/lib/copilot.ts`](../build/lib/copilot.ts))
et à la détection de plateforme ([`src/vs/base/common/platform.ts`](../src/vs/base/common/platform.ts)).
