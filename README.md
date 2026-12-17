<p align="center"><img src="app/src/main/res/drawable-nodpi/ic_launcher_foreground.png" width="92" alt="" /></p>
<h1 align="center">SubHub</h1>
<p align="center"><strong>One Contract, two Android workspaces.</strong><br/>
Agree on limits, run sessions, review tasks and spend earned Points together.</p>

<p align="center">
  <a href="https://github.com/nyxbydesign/SubHub/releases/latest"><strong>Download for Android</strong></a> ·
  <a href="#get-started">Get started</a> ·
  <a href="docs/screenshots/walkthrough/README.md">Gallery</a> ·
  <a href="#updates-and-development">Build</a>
</p>

<p align="center">
  <a href="docs/screenshots/walkthrough/dom-overview.webp"><img src="docs/screenshots/walkthrough/dom-overview.webp" width="31%" alt="Dom overview" /></a>
  <a href="docs/screenshots/walkthrough/sub-overview.webp"><img src="docs/screenshots/walkthrough/sub-overview.webp" width="31%" alt="Sub overview" /></a>
  <a href="docs/screenshots/walkthrough/dom-subs.webp"><img src="docs/screenshots/walkthrough/dom-subs.webp" width="31%" alt="Dom subs" /></a>
</p>

In **Dom**, choose a partner, edit their Contract and review requests. **Sub** shows what’s active on this phone, what’s due next and what you’ve agreed to share.

Every screenshot comes from the Android app. The examples use several demo setups with synthetic profiles, tasks and balances. Tap any screen to enlarge it.

<p align="center">
  <a href="#contract">Contract</a> · <a href="#censor">Censor</a> · <a href="#atmosphere">Atmosphere</a> ·
  <a href="#tasks">Tasks</a> · <a href="#points">Points</a> · <a href="#wallet">Wallet</a> ·
  <a href="#journal-and-progress">Journal</a> · <a href="#privacy-and-control">Privacy</a>
</p>

## Get started

<p align="center">
  <a href="docs/screenshots/walkthrough/tour.png"><img src="docs/screenshots/walkthrough/tour.png" width="42%" alt="Choose Sub and Dom roles" /></a>
  <a href="docs/screenshots/walkthrough/setup-sub.png"><img src="docs/screenshots/walkthrough/setup-sub.png" width="42%" alt="Setting a PIN for switching to Dom" /></a>
</p>

1. Install SubHub on **Android 8.0 or newer**. Choose the `-universal.apk` file if you’re unsure which APK to use. Each release includes SHA-256 checksums.
2. Select **Dom**, **Sub**, or both roles. Selecting both gives you separate workspaces on one device and asks you to set a PIN for switching from Sub to Dom.
3. On Dom, open **Subs → Add Sub**. On Sub, choose **Pair with Dom** during setup or under **Settings → Keyholder**. Compare fingerprints on both devices and approve the pair. [Pairing and recovery](docs/remote-pairing.md)
4. Open the selected Sub’s **Contract** on Dom to configure the rules. Review the applied Contract on Sub and grant the Android access needed by the features you use.

On separate phones, check the applied Contract after a change. If a phone is offline, the update can still be waiting to sync.

<p align="center">
  <a href="docs/screenshots/walkthrough/dom-paired-profile.webp"><img src="docs/screenshots/walkthrough/dom-paired-profile.webp" width="42%" alt="Dom paired profile" /></a>
  <a href="docs/screenshots/walkthrough/sub-keyholder.webp"><img src="docs/screenshots/walkthrough/sub-keyholder.webp" width="42%" alt="Sub keyholder" /></a>
</p>

**Keyholder codes** · When using an authenticator, scan the setup code and confirm with a fresh six-digit code. Keep automatic time enabled on both phones.

**Trying it solo?** Open Demo Sub to explore a local profile. Its sessions, limits and ledger stay separate from a paired person’s records.

## Contract

**Dom sets the terms. Sub checks what arrived.** Choose apps, duration and features, then apply the Contract. A delivered change can still be waiting for artwork or for the other phone to apply it.

<p align="center">
  <a href="docs/screenshots/walkthrough/dom-contract.webp"><img src="docs/screenshots/walkthrough/dom-contract.webp" width="42%" alt="Dom contract" /></a>
  <a href="docs/screenshots/walkthrough/dom-apps.webp"><img src="docs/screenshots/walkthrough/dom-apps.webp" width="42%" alt="Dom apps" /></a>
</p>

### Daily limits and extra time

Chrome gets **20 minutes** and Google Play Store gets **10 minutes** each day. After 12 minutes in Chrome, 8 remain. The store still has all 10. Switch to a shared allowance to let both draw from one pool.

When an app runs out of time, Sub can request more. Dom can decline or grant an extension for today. An extra 5 minutes tonight leaves tomorrow’s allowance unchanged.

<p align="center">
  <a href="docs/screenshots/walkthrough/dom-limits.webp"><img src="docs/screenshots/walkthrough/dom-limits.webp" width="42%" alt="Dom limits" /></a>
  <a href="docs/screenshots/walkthrough/sub-contract.webp"><img src="docs/screenshots/walkthrough/sub-contract.webp" width="42%" alt="Sub contract" /></a>
</p>

**Session controls** · With the Sub’s Hardcore control consent and App Mode ready, Dom can start a permanent session using the applied Contract. Dom can also end the observed active session from the paired profile. [Remote controls and recovery](docs/remote-pairing.md#shared-information-and-controls)

## Censor

Choose which images and visible text to cover in the included apps. Detection runs on the phone. **App Mode** uses Accessibility. **Screen Capture** uses Android’s capture permission. Detection can miss content, especially during fast movement.

<p align="center">
  <a href="docs/screenshots/walkthrough/dom-censor.webp"><img src="docs/screenshots/walkthrough/dom-censor.webp" width="31%" alt="Dom censor" /></a>
  <a href="docs/screenshots/walkthrough/dom-censor-capture.webp"><img src="docs/screenshots/walkthrough/dom-censor-capture.webp" width="31%" alt="Dom censor capture" /></a>
  <a href="docs/screenshots/walkthrough/dom-censor-filters.webp"><img src="docs/screenshots/walkthrough/dom-censor-filters.webp" width="31%" alt="Dom censor filters" /></a>
</p>

### Appearance and gallery exports

Keep the same filters and change how covered regions look. Try a blur, pixelation, privacy tape or a custom image. Adjust the border and save a look as a preset.

<p align="center">
  <a href="docs/screenshots/walkthrough/dom-censor-appearance.webp"><img src="docs/screenshots/walkthrough/dom-censor-appearance.webp" width="42%" alt="Dom censor appearance" /></a>
  <a href="docs/screenshots/walkthrough/dom-censor-border.webp"><img src="docs/screenshots/walkthrough/dom-censor-border.webp" width="42%" alt="Dom censor border" /></a>
</p>

**Censor photos & videos** also makes local copies of photos and videos. Start with the live settings, adjust the export independently and preview a frame. Originals stay in place unless you approve deletion.

<p align="center">
  <a href="docs/screenshots/walkthrough/export.png"><img src="docs/screenshots/walkthrough/export.png" width="42%" alt="Export" /></a>
  <a href="docs/screenshots/walkthrough/presets.png"><img src="docs/screenshots/walkthrough/presets.png" width="42%" alt="Presets" /></a>
</p>

## Atmosphere

<p align="center">
  <a href="docs/screenshots/walkthrough/whispers.png"><img src="docs/screenshots/walkthrough/whispers.png" width="42%" alt="Whispers" /></a>
  <a href="docs/screenshots/walkthrough/storm.png"><img src="docs/screenshots/walkthrough/storm.png" width="42%" alt="Storm" /></a>
</p>

| Control | What the pair can set up |
| --- | --- |
| Whispers | Choose a message preset and the apps where it appears. |
| Popup Storm | Choose an image folder, set intensity and preview for 10 seconds. The paired demo Sub has opted out of this feature. |
| Gagging | Set word replacements for typing with SubHub Keyboard. Sub can switch keyboards at any time. |

<p align="center">
  <a href="docs/screenshots/walkthrough/sub-atmosphere.webp"><img src="docs/screenshots/walkthrough/sub-atmosphere.webp" width="42%" alt="Sub atmosphere" /></a>
  <a href="docs/screenshots/walkthrough/keyboard.png"><img src="docs/screenshots/walkthrough/keyboard.png" width="42%" alt="Keyboard" /></a>
</p>

**Keyboard settings** belong to this phone. Preview English and German layouts, change suggestions, key sizes and colors, or manage clipboard shortcuts. Turning off clipboard history stops new collection and keeps existing pins.

## Tasks

For the daily **Evening check-in**, Sub sends a photo and a note, then Dom reviews the submission. A pending review earns no Points yet.

<p align="center">
  <a href="docs/screenshots/walkthrough/sub-tasks.webp"><img src="docs/screenshots/walkthrough/sub-tasks.webp" width="31%" alt="Sub tasks" /></a>
  <a href="docs/screenshots/walkthrough/sub-task-proof.webp"><img src="docs/screenshots/walkthrough/sub-task-proof.webp" width="31%" alt="Sub task proof" /></a>
  <a href="docs/screenshots/walkthrough/dom-task-review.webp"><img src="docs/screenshots/walkthrough/dom-task-review.webp" width="31%" alt="Dom task review" /></a>
</p>

Mix one-time assignments with weekday routines. For example, give **5 Points** for a daily check-in and **15** for packing the telescope on Friday. The week view shows each occurrence. Changing a routine keeps earlier submissions intact. [Deadlines, proof and review](docs/tasks.md)

## Points

Each approved task earns its reward once. Dom can also give a bonus. Follow the **190-point Friday bonus** through the shop.

<p align="center">
  <a href="docs/screenshots/walkthrough/shop.png"><img src="docs/screenshots/walkthrough/shop.png" width="42%" alt="Two purchases waiting to sync with 45 Points held" /></a>
  <a href="docs/screenshots/walkthrough/points-overview-native.png"><img src="docs/screenshots/walkthrough/points-overview-native.png" width="42%" alt="Shop with 120 available and 70 spent" /></a>
</p>

| Purchase | Price | How to use it |
| --- | ---: | --- |
| Pick dessert | 5 | Request approval |
| Movie night | 40 | Request approval |
| Choose music | 25 | Use directly |

The first two purchases put **45 on hold**, leaving **145 available** while they sync. After all three purchases settle, **70 spent** and **120 available** add up to the original 190. Sub uses *Choose music*. Dom can return it to Inventory from History.

<p align="center">
  <a href="docs/screenshots/walkthrough/points-inventory-native.png"><img src="docs/screenshots/walkthrough/points-inventory-native.png" width="42%" alt="Inventory with two approval requests and one direct use" /></a>
  <a href="docs/screenshots/walkthrough/points-history-native.png"><img src="docs/screenshots/walkthrough/points-history-native.png" width="42%" alt="Dom history with the option to return Choose music" /></a>
</p>

Dom sets prices, item icons and approval rules. Sub can buy rewards in the shop, keep them in Inventory and use them later. A custom reward can mean choosing dessert. Other items can grant app time or pause selected features. Activity records what happened.

## Wallet

**Points and payments are separate.** A movie-night reward uses Points. An optional Tribute uses Wallet. Dom can set rules, spending caps and paid pauses. Sub can inspect the terms and settle eligible Tributes through PayPal.

<p align="center">
  <a href="docs/screenshots/walkthrough/dom-wallet.webp"><img src="docs/screenshots/walkthrough/dom-wallet.webp" width="42%" alt="Dom wallet" /></a>
  <a href="docs/screenshots/walkthrough/wallet-rules.png"><img src="docs/screenshots/walkthrough/wallet-rules.png" width="42%" alt="Wallet rules" /></a>
</p>

An assessed Tribute and a completed payment appear separately. Auto-Pay during permanent sessions requires separate local consent. [Wallet and Tributes](docs/paypal-penance.md) · [PayPal setup](docs/paypal-setup.md)

## Journal and progress

Write a private note, record a voice entry or add an attachment. Both roles can share individual entries with a paired person. For example, share *“Three meteors before the tea went cold”* and keep the rest of the night’s notes private.

<p align="center">
  <a href="docs/screenshots/walkthrough/sub-journal.webp"><img src="docs/screenshots/walkthrough/sub-journal.webp" width="23%" alt="Sub journal" /></a>
  <a href="docs/screenshots/walkthrough/sub-profile.webp"><img src="docs/screenshots/walkthrough/sub-profile.webp" width="23%" alt="Sub profile" /></a>
  <a href="docs/screenshots/walkthrough/sub-stats.webp"><img src="docs/screenshots/walkthrough/sub-stats.webp" width="23%" alt="Sub stats" /></a>
  <a href="docs/screenshots/walkthrough/sub-achievements.webp"><img src="docs/screenshots/walkthrough/sub-achievements.webp" width="23%" alt="Sub achievements" /></a>
</p>

Open **Profile** for statistics and achievements. Dom’s [Activity](docs/remote-pairing.md#activity) shows tracked app visits, limits reached, assessed Tributes and verified payments. Check when the other phone last synced before treating those records as current.

## Privacy and control

Detection runs on-device. Paired devices exchange supported data over encrypted peer connections. A relay can carry the encrypted traffic when a direct connection is unavailable. Pending changes stay on the devices until they reconnect.

The Sub can manage feature participation from their own Profile. Optional **Hardcore Mode** makes protection harder to remove and still honors those feature choices. Android controls access to Accessibility, screen capture, overlays, notifications, and Device Admin.

The optional **Device Access** feature requires Hardcore Mode, separate Sub approval, and the relevant Android permissions. Live screen sharing asks for Android consent each time. The Sub can revoke future access. [Sharing permissions and limits](docs/remote-pairing.md#device-access)

With the corresponding permissions, Device Access can share contacts, messages, notifications, apps, files and a current device status snapshot. Switching it off stops future access. Files already downloaded stay with the recipient.

### Settings on each phone

**App Lock** uses the phone’s biometric or screen lock. **Discreet Mode** uses a neutral launcher icon and name, plain notifications and hidden Recents previews. Android settings can still identify SubHub.

<p align="center">
  <a href="docs/screenshots/walkthrough/settings.png"><img src="docs/screenshots/walkthrough/settings.png" width="42%" alt="Settings" /></a>
  <a href="docs/screenshots/walkthrough/sub-settings.webp"><img src="docs/screenshots/walkthrough/sub-settings.webp" width="42%" alt="Sub settings" /></a>
</p>

Choose which notifications to receive, check Android permissions in Device Setup, or open Help & About. Diagnostics helps check connection and service state when the phones disagree.

<p align="center">
  <a href="docs/screenshots/walkthrough/help.png"><img src="docs/screenshots/walkthrough/help.png" width="31%" alt="Help" /></a>
  <a href="docs/screenshots/walkthrough/diagnostics.png"><img src="docs/screenshots/walkthrough/diagnostics.png" width="31%" alt="Diagnostics" /></a>
  <a href="docs/screenshots/walkthrough/updates.png"><img src="docs/screenshots/walkthrough/updates.png" width="31%" alt="Updates" /></a>
</p>

## Updates and development

Stable releases are the default. Turn on **Development updates** in Settings → Updates to see prereleases. Release cards start expanded. With Development updates on, stable cards start collapsed. When you turn Development updates off, the installed build stays in place until a newer stable build is available. Upgrades preserve applied settings and artwork from remote-enabled SubHub 0.6.5 builds onward.

Build with JDK 17 and Android SDK 35. Run `./gradlew testDebugUnitTest lintDebug assembleDebug` from the repository root. On Windows, use `gradlew.bat`. The universal debug APK is under `app/build/outputs/apk/debug/`.

Open changes against `dev` for prereleases. `master` is the stable release branch. [Build and release guidance](AGENTS.md) · [Architecture](docs/architecture.md) · [License](LICENSE)
