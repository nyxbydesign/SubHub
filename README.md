<p align="center">
  <img src="app/src/main/res/drawable-nodpi/ic_launcher_foreground.png" alt="SubHub app icon" width="96"/>
</p>
<h1 align="center">SubHub</h1>
<p align="center">Set a shared Contract, run sessions, and review tasks from separate Dom and Sub workspaces on Android.</p>
<p align="center">
  <a href="https://github.com/nyxbydesign/SubHub/releases/latest"><strong>Download for Android</strong></a> ·
  <a href="docs/screenshots/walkthrough/README.md"><strong>Screen gallery</strong></a> ·
  <a href="docs/remote-pairing.md">Pairing guide</a>
</p>

<p align="center">
  <a href="docs/screenshots/walkthrough/dom-contract.webp"><img src="docs/screenshots/walkthrough/dom-contract.webp" alt="Dom Contract on the paired Android emulator" width="38%" /></a>
  &nbsp;
  <a href="docs/screenshots/walkthrough/sub-overview.webp"><img src="docs/screenshots/walkthrough/sub-overview.webp" alt="Sub Overview showing the paired Dom and an inactive session" width="38%" /></a>
</p>

## Start with a pair

1. Install SubHub on **Android 8.0 or newer**. Choose the `-universal.apk` file if you’re unsure which APK to use. Each release includes SHA-256 checksums.
2. Choose **Dom**, **Sub**, or **Both**. Choosing Both gives you separate workspaces on one device and asks you to set a PIN for switching from Sub to Dom.
3. On Dom, open **Subs → Add Sub**. On Sub, choose **Pair with Dom** during setup or under **Settings → Keyholder**. Compare fingerprints on both devices and approve the pair. [Pairing and recovery](docs/remote-pairing.md)
4. Open the selected Sub’s **Contract** on Dom to configure the rules. Review the applied Contract on Sub and grant the Android access needed by the features you use.

## Contract and session controls

Choose the included apps, set individual or shared daily allowances, and configure the next session. Sub shows the applied rules, current allowances, and session status. On linked devices, check that a change was applied before relying on it.

<p align="center">
  <a href="docs/screenshots/walkthrough/sub-contract.webp"><img src="docs/screenshots/walkthrough/sub-contract.webp" alt="Sub Contract with two distinct daily app allowances" width="32%" /></a>
  <a href="docs/screenshots/walkthrough/dom-censor.webp"><img src="docs/screenshots/walkthrough/dom-censor.webp" alt="Paired Censor editor with separate appearance, capture, and filter controls" width="32%" /></a>
  <a href="docs/screenshots/walkthrough/dom-wallet.webp"><img src="docs/screenshots/walkthrough/dom-wallet.webp" alt="Dom Wallet controls for spending caps and paid pause" width="32%" /></a>
</p>

- **Censor** detects explicit images and text on the device and draws a configurable overlay. Choose detection rules, capture settings, and how the overlay looks.
- **Atmosphere** opens from Contract. Whispers, Popup Storm, and Gagging share one page. Whispers opens first, and the open panel shows its controls directly. The Sub’s consent determines which features the Dom can edit.
- **SubHub Keyboard** settings are in global Settings. Preview changes to suggestions, English and German dictionaries and layouts, clipboard shortcuts, key sizing, and colors. Preferences apply only on the current phone and do not change a paired Gag contract. Turn Clipboard history off to stop the keyboard from collecting recent clips; Android's own clipboard and prior pins are not cleared.
- **Wallet** handles optional Tributes and spending caps. The Wallet records assessed Tributes separately from completed PayPal payments. Auto-Pay during permanent sessions requires separate local consent. [Wallet and Tributes](docs/paypal-penance.md) · [PayPal setup](docs/paypal-setup.md)

## Tasks, Journal, and progress

Assign one-time or recurring tasks with instructions and optional media. Sub can submit text or a photo, or request review outside the app. Dom approves or declines each submission. [Task delivery and review](docs/tasks.md)

<p align="center">
  <a href="docs/screenshots/walkthrough/sub-tasks.webp"><img src="docs/screenshots/walkthrough/sub-tasks.webp" alt="Sub Tasks with the example evening check-in pending review" width="32%" /></a>
  <a href="docs/screenshots/walkthrough/dom-task-review.webp"><img src="docs/screenshots/walkthrough/dom-task-review.webp" alt="Dom reviewing the example task with a photo and text submission" width="32%" /></a>
  <a href="docs/screenshots/walkthrough/sub-journal.webp"><img src="docs/screenshots/walkthrough/sub-journal.webp" alt="An example Journal entry with its Share with Dom switch off" width="32%" /></a>
</p>

Both roles have a Journal for text, voice notes, and attachments. Share entries individually with paired people. Profile shows the available statistics, activity history, and achievements. [See both workspaces and the settings screens](docs/screenshots/walkthrough/README.md)

## Privacy and control

Detection runs on-device. Paired devices exchange supported data over encrypted peer connections. A relay can carry the encrypted traffic when a direct connection is unavailable. Pending changes stay on the devices until they reconnect.

The Sub can manage feature participation from their own Profile. Optional **Hardcore Mode** makes protection harder to remove and still honors those feature choices. Android controls access to Accessibility, screen capture, overlays, notifications, and Device Admin.

The optional **Device Access** feature requires Hardcore Mode, separate Sub approval, and the relevant Android permissions. Live screen sharing asks for Android consent each time. The Sub can revoke future access. [Sharing permissions and limits](docs/remote-pairing.md#device-access)

## Updates and development

Stable releases are the default. Turn on **Development updates** in Settings → Updates to see prereleases. Release cards start expanded. With Development updates on, stable cards start collapsed. When you turn Development updates off, the installed build stays in place until a newer stable build is available. Upgrades preserve applied settings and artwork from remote-enabled SubHub 0.6.5 builds onward.

Build with JDK 17 and Android SDK 35. Run `./gradlew testDebugUnitTest lintDebug assembleDebug` from the repository root. On Windows, use `gradlew.bat`. The universal debug APK is under `app/build/outputs/apk/debug/`.

Open changes against `dev` for prereleases. `master` is the stable release branch. [Build and release guidance](AGENTS.md) · [Architecture](docs/architecture.md) · [License](LICENSE)
