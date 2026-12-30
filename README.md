# KornLinux

Un Linux pour téléphone dans un seul APK : Claude, un navigateur, Brave, un terminal et un gestionnaire de fichiers, posés sur
Ubuntu 24.04. Sans root, pour Android 11 et plus, en ARM64.

## Compiler

Il faut Linux, un JDK 17 ou plus, Python 3, gawk, make, cmake, bison, git, `gcc-aarch64-linux-gnu`, les en-têtes de GTK 3
(`libgtk-3-dev`), et le SDK Android avec `platforms;android-36`, `build-tools;36.0.0` et `ndk;28.2.13676358`.

```sh
export ANDROID_HOME=/chemin/vers/le/sdk
tools/build-proot.sh          # moteur PRoot
tools/build-rootfs.py         # système Ubuntu
tools/build-x11.sh            # écran graphique
tools/build-im.sh             # clavier et fenêtres des logiciels Linux
tools/build-words.py          # mots de la correction (déjà dans Git, à refaire seulement s'ils changent)
./gradlew :app:assembleRelease
```

L'APK est dans `app/build/outputs/apk/release/`.

`node tools/test-computer.js` vérifie que les sites voient un ordinateur dans Navigateur (il faut Playwright).
`./gradlew :app:testReleaseUnitTest` vérifie la correction automatique.

## Signature

`kornlinux.jks` et `keystore.properties` ne sont pas dans Git. Sans eux, aucune mise à jour ne peut
s'installer par-dessus l'appli : garde-en une copie en lieu sûr.

## Code

Dans `app/src/main/java/org/kornlinux/` :

| Fichier | Rôle |
| --- | --- |
| `MainActivity.kt` | Plein écran, démarrage, liens et partages reçus d'Android |
| `Shell.kt`, `Apps.kt`, `Ui.kt` | Ce que partagent les applis : ouverture, réglages, liste des applis, menus et boîtes |
| `Linux.kt` | Installation d'Ubuntu, lancement par PRoot, paquets, journal |
| `Desk.kt`, `HomeView.kt`, `IconView.kt`, `RecentsView.kt`, `Motion.kt` | Accueil, trait du bas, applis ouvertes, écran partagé, animations |
| `Claude.kt` | Installation, versions et lancement de Claude |
| `LinuxScreen.kt`, `DisplayService.kt`, `Bus.kt` | Écran des logiciels à fenêtres, et leurs demandes à KornLinux |
| `TerminalScreen.kt`, `KeyRow.kt` | Terminal et rangée de touches |
| `BrowserScreen.kt`, `BrowserTab.kt`, `ProjectSite.kt`, `Downloads.kt` | Navigateur, projets web, téléchargements |
| `FilesScreen.kt`, `FileWork.kt`, `Places.kt`, `TextEditor.kt` | Fichiers, copies et archives, éditeur de texte |
| `Sharing.kt`, `FileShare.kt` | Échange de fichiers avec les applis d'Android |
| `CatalogScreen.kt`, `Catalog.kt`, `Installer.kt`, `AppIcons.kt` | Catalogue, installation, suppression, icônes |
| `SettingsScreen.kt`, `Backup.kt`, `Work.kt` | Réglages, sauvegarde, travaux longs |
| `KeepAlive.kt`, `Performance.kt` | Travail en arrière-plan, modes, menus d'Android bloqués, Shizuku |
| `ProcessLimit.kt` | Limite de 32 programmes d'Android : prévenir et la faire lever |
| `KeyboardService.kt`, `SmallKeyboard.kt` | Petit clavier, dans son propre processus, et son activation |
| `Typing.kt`, `Speller.kt` | Correction automatique du petit clavier, en français et en anglais |
| `GestureLayer.kt`, `LogoView.kt` | Gestes au doigt, logo K |

Ailleurs :

| Dossier | Rôle |
| --- | --- |
| `app/src/main/assets/linux/` | Fichiers copiés dans Ubuntu : lancement des logiciels à fenêtres, ouverture des liens |
| `app/src/main/res/raw/computer.js` | Ce qui présente KornLinux aux sites comme un PC |
| `x11/` | Partie Android de [Termux:X11](https://github.com/termux/termux-x11), commit 13d796d, réduite pour KornLinux |
| `terminal-emulator/`, `terminal-view/` | Modules de [Termux](https://github.com/termux/termux-app), commit e61a5be ; changements marqués `KornLinux` |

## Licences

PRoot : GPL 2. Termux:X11 : GPL 3, qui s'applique donc à tout APK partagé. Modules Termux : Apache 2.0. Shizuku : Apache 2.0.
Inter et JetBrains Mono : OFL 1.1. Mots de la correction : CC BY-SA 4.0, GPL 2 et SCOWL. Ubuntu : licences de chaque paquet, dans `/usr/share/doc`. À vérifier avant tout partage public.
