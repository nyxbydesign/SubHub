<h1 align="center">SubHub</h1>
<p align="center">
  <strong>An Android app for D/s couples</strong><br/>
  Agree on phone limits, set up daily rituals and turn completed tasks into rewards.
</p>

<p align="center">
  <a href="https://github.com/nyxbydesign/SubHub/releases/latest"><strong>Download for Android</strong></a> ·
  <a href="#get-started">Setup</a> ·
  <a href="#features">Features</a> ·
  <a href="#privacy-and-control">Privacy</a> ·
  <a href="docs/screenshots/walkthrough/README.md">Gallery</a> ·
  <a href="#build-and-contribute">Build</a>
</p>

<p align="center">
  <a href="docs/screenshots/walkthrough/contract.png"><img src="docs/screenshots/walkthrough/contract.png" width="31%" alt="Kit’s Contract with Mira, 12 filters and two limits" /></a>
  <a href="docs/screenshots/walkthrough/rituals.png"><img src="docs/screenshots/walkthrough/rituals.png" width="31%" alt="Mira’s Tasks for Kit with two routines and a one-time assignment" /></a>
  <a href="docs/screenshots/walkthrough/points-overview-native.png"><img src="docs/screenshots/walkthrough/points-overview-native.png" width="31%" alt="Kit’s shop and inventory after spending 70 Points" /></a>
</p>

**SubHub works on one phone or two.** In the Dom workspace, choose a partner, edit their Contract, review check-ins and stock the reward shop. In Sub, see which rules are active, choose the features you participate in, submit tasks and spend Points.

Pairing needs no central account. The screenshots show the Android app with fictional profiles and sample data. Select any screen to enlarge it.

## Get started

Download the latest stable release for **Android 8.0 or newer**. Choose the APK ending in `-universal.apk` if you’re unsure which one fits your phone. Each release includes SHA-256 checksums.

| Your setup | First steps |
| --- | --- |
| Try it solo | Open **Demo Sub** in Dom to explore a local profile with its own sessions, limits and ledger. |
| Share one phone | Select both roles during setup. Set a PIN for switching from Sub to Dom. |
| Pair two phones | Choose Dom on one phone and Sub on the other. On Dom, open **Subs → Add Sub**. On Sub, choose **Pair with Dom** during setup or under **Settings → Keyholder**. Compare fingerprints and approve on both phones. |

**For your first session**, agree on a stop signal and how to end the session. Start with one app and a short allowance. Set it in the Sub’s Contract on Dom, then check the applied rules on Sub. Grant only the Android permissions needed for the features you’ve chosen.

<details>
<summary><strong>Setup screens and offline keyholder codes</strong></summary>

<p align="center">
  <a href="docs/screenshots/walkthrough/tour.png"><img src="docs/screenshots/walkthrough/tour.png" width="41%" alt="Selecting roles" /></a>
  <a href="docs/screenshots/walkthrough/setup-sub.png"><img src="docs/screenshots/walkthrough/setup-sub.png" width="41%" alt="PIN setup for switching to Dom" /></a>
</p>

After pairing, Dom can open the Sub’s **Connection → Keyholder code**. The short-lived code works offline on Sub and can be used once. Keep both phones’ clocks accurate. [Pairing, unpairing and recovery](docs/remote-pairing.md)

</details>

## Features

### Contract, sessions and app limits

A Contract holds the rules for one Sub. Choose the included apps, session duration and participating features. **Individual allowances** give each app its own daily clock. A **shared allowance** gives several apps one pool. When time runs out, Sub can request extra minutes and Dom can approve an extension for today or decline.

<p align="center">
  <a href="docs/screenshots/walkthrough/limits.png"><img src="docs/screenshots/walkthrough/limits.png" width="41%" alt="Individual daily allowances for Chrome and YouTube with the shared limit off" /></a>
  <a href="docs/screenshots/walkthrough/filters.png"><img src="docs/screenshots/walkthrough/filters.png" width="41%" alt="Kit’s High detection, Blackout and App Mode settings" /></a>
</p>

On paired devices, check that a change shows as applied before relying on it. Dom can end an active session from the paired profile. Starting a permanent session remotely requires the Sub’s Hardcore control consent and a ready App Mode service. [Remote session controls](docs/remote-pairing.md#shared-information-and-controls)

<details>
<summary><strong>Dom view · profile, Contract and included apps</strong></summary>

<p align="center">
  <a href="docs/screenshots/walkthrough/dom-paired-profile.webp"><img src="docs/screenshots/walkthrough/dom-paired-profile.webp" width="31%" alt="Paired Sub profile" /></a>
  <a href="docs/screenshots/walkthrough/dom-contract.webp"><img src="docs/screenshots/walkthrough/dom-contract.webp" width="31%" alt="Dom editing a Contract" /></a>
  <a href="docs/screenshots/walkthrough/dom-apps.webp"><img src="docs/screenshots/walkthrough/dom-apps.webp" width="31%" alt="App selection" /></a>
</p>

</details>

### Censor and media exports

Choose which images and visible text to cover in selected apps. Detection runs on the phone. **App Mode** uses Accessibility, while **Screen Capture** uses Android’s capture permission. Fast movement can cause missed detections.

Set the detection level independently of the look. Choose Blackout, blur, pixelation, privacy tape or custom artwork, adjust the border and save your own presets.

**Censor photos & videos** creates local copies. Preview a frame and adjust export settings without changing live censoring. Originals stay in place unless you approve deletion.

<details>
<summary><strong>Detection, capture and filters</strong></summary>

<p align="center">
  <a href="docs/screenshots/walkthrough/dom-censor.webp"><img src="docs/screenshots/walkthrough/dom-censor.webp" width="31%" alt="Dom censor" /></a>
  <a href="docs/screenshots/walkthrough/dom-censor-capture.webp"><img src="docs/screenshots/walkthrough/dom-censor-capture.webp" width="31%" alt="Dom censor capture" /></a>
  <a href="docs/screenshots/walkthrough/dom-censor-filters.webp"><img src="docs/screenshots/walkthrough/dom-censor-filters.webp" width="31%" alt="Dom censor filters" /></a>
</p>

</details>

<details>
<summary><strong>Appearance, borders, presets and exports</strong></summary>

<p align="center">
  <a href="docs/screenshots/walkthrough/dom-censor-appearance.webp"><img src="docs/screenshots/walkthrough/dom-censor-appearance.webp" width="41%" alt="Dom censor appearance" /></a>
  <a href="docs/screenshots/walkthrough/dom-censor-border.webp"><img src="docs/screenshots/walkthrough/dom-censor-border.webp" width="41%" alt="Dom censor border" /></a>
</p>

<p align="center">
  <a href="docs/screenshots/walkthrough/presets.png"><img src="docs/screenshots/walkthrough/presets.png" width="41%" alt="Presets" /></a>
  <a href="docs/screenshots/walkthrough/export.png"><img src="docs/screenshots/walkthrough/export.png" width="41%" alt="Export" /></a>
</p>

</details>

### Atmosphere and SubHub Keyboard

| Feature | What you can do |
| --- | --- |
| Whispers | Choose a message pack, adjust intensity and pick the apps where messages appear. |
| Popup Storm | Select an image folder, tune the intensity and preview the effect for ten seconds. |
| Gagging | Agree on word replacements for typing with SubHub Keyboard. Sub can switch keyboards at any time. |

Keyboard preferences stay on the current phone. Preview English and German layouts, adjust key size and colors, or manage suggestions and clipboard shortcuts. Turning off clipboard history stops new collection and keeps existing pins.

<details>
<summary><strong>Whispers, Popup Storm, participation and keyboard preview</strong></summary>

<p align="center">
  <a href="docs/screenshots/walkthrough/whispers.png"><img src="docs/screenshots/walkthrough/whispers.png" width="41%" alt="Whispers" /></a>
  <a href="docs/screenshots/walkthrough/storm.png"><img src="docs/screenshots/walkthrough/storm.png" width="41%" alt="Storm" /></a>
</p>

<p align="center">
  <a href="docs/screenshots/walkthrough/sub-atmosphere.webp"><img src="docs/screenshots/walkthrough/sub-atmosphere.webp" width="41%" alt="Sub atmosphere" /></a>
  <a href="docs/screenshots/walkthrough/keyboard.png"><img src="docs/screenshots/walkthrough/keyboard.png" width="41%" alt="Keyboard" /></a>
</p>

</details>

### Tasks and reviews

Set a one-time assignment or repeat a routine on selected weekdays. Add instructions, optional media, a deadline and a Points reward. Sub can submit text or a photo, or ask for an in-person review. Dom approves or declines the submission.

<p align="center">
  <a href="docs/screenshots/walkthrough/sub-tasks.webp"><img src="docs/screenshots/walkthrough/sub-tasks.webp" width="31%" alt="Daily check-in awaiting review" /></a>
  <a href="docs/screenshots/walkthrough/sub-task-proof.webp"><img src="docs/screenshots/walkthrough/sub-task-proof.webp" width="31%" alt="Sub preparing a photo and a note" /></a>
  <a href="docs/screenshots/walkthrough/dom-task-review.webp"><img src="docs/screenshots/walkthrough/dom-task-review.webp" width="31%" alt="Dom reviewing the submitted proof" /></a>
</p>

The week view separates each occurrence. Editing a routine preserves earlier submissions. Each approved occurrence pays its reward once. [Scheduling, deadlines and review](docs/tasks.md)

### Points, shop and inventory

Dom can award a bonus or tie Points to tasks. Give each shop item a name, icon and price, then decide whether using it needs approval. Offer extra app time, a temporary feature pause or a custom treat like choosing the next film.

Sub buys items in the shop and keeps them in Inventory until ready. **Held** Points are waiting for purchases to sync. History shows purchases and uses, and Dom can return a used custom reward to Inventory.

<details>
<summary><strong>Try the numbers · Friday with Mira and Kit</strong></summary>

> **Mira · Dom** “Two mugs, one film. I’m picking the genre.”<br/>
> **Kit · Sub** “Then I’m buying the veto.”

| When | Mira’s request | On approval |
| --- | --- | ---: |
| 09:00 · Daily | **Morning check-in** — “Send one intention and one boundary for today.” | +5 |
| 18:00 · Friday | **Set the scene** — “Set out two mugs and choose a film for us.” | +15 |
| 22:00 · Daily | **Goodnight report** — “Tell me one thing you loved and one thing to change.” | +10 |

Kit can submit a note or photo, or ask Mira to review in person. Each approved occurrence pays once. All three are still scheduled in the screenshot. Together they’re worth **30 Points**, enough for dessert and the playlist.

Mira adds **190 Points** as a separate *Friday treats* bonus. Kit immediately tests the limits of her generosity.

<p align="center">
  <a href="docs/screenshots/walkthrough/shop.png"><img src="docs/screenshots/walkthrough/shop.png" width="31%" alt="Dessert and movie veto pending sync with 45 Points held" /></a>
  <a href="docs/screenshots/walkthrough/points-inventory-native.png"><img src="docs/screenshots/walkthrough/points-inventory-native.png" width="31%" alt="Kit’s three rewards with Request use and Use actions" /></a>
  <a href="docs/screenshots/walkthrough/points-history-native.png"><img src="docs/screenshots/walkthrough/points-history-native.png" width="31%" alt="Mira’s view of Kit’s purchases and playlist redemption" /></a>
</p>

| In the shop | Price | What happens next |
| --- | ---: | --- |
| Dessert first | 5 | Kit requests it. Mira gets to say yes to cookies before dinner. |
| Date night veto | 40 | Mira approves a change of film. The third sequel can wait. |
| Pick the playlist | 25 | Kit taps **Use**. No second approval needed. |

The first two purchases hold **45 Points** while they sync. Once all three settle, Kit has **120 left**. Mira can return the playlist reward to Inventory from History if the speakers die halfway through dinner.

</details>

### Wallet and Tributes

**Points and payments are separate.** You can use the reward shop without setting up PayPal. Wallet supports optional Tribute rules, spending caps and paid pauses. Sub can review the terms and settle eligible Tributes.

An assessed Tribute and a completed payment appear separately. Auto-Pay during permanent sessions requires separate local consent. [Wallet and Tributes](docs/paypal-penance.md) · [PayPal setup](docs/paypal-setup.md)

<details>
<summary><strong>Wallet rules and spending controls</strong></summary>

<p align="center">
  <a href="docs/screenshots/walkthrough/dom-wallet.webp"><img src="docs/screenshots/walkthrough/dom-wallet.webp" width="41%" alt="Dom wallet" /></a>
  <a href="docs/screenshots/walkthrough/wallet-rules.png"><img src="docs/screenshots/walkthrough/wallet-rules.png" width="41%" alt="Wallet rules" /></a>
</p>

</details>

### Journal, activity and achievements

Both roles can write entries, record voice notes and add attachments. Share an individual entry with a partner and keep the rest private. Profile shows statistics and achievements. Dom’s [Activity](docs/remote-pairing.md#activity) shows tracked app visits, limits reached, assessed Tributes and verified payments.

<details>
<summary><strong>Journal and progress screens</strong></summary>

<p align="center">
  <a href="docs/screenshots/walkthrough/sub-journal.webp"><img src="docs/screenshots/walkthrough/sub-journal.webp" width="41%" alt="Sub journal" /></a>
  <a href="docs/screenshots/walkthrough/sub-profile.webp"><img src="docs/screenshots/walkthrough/sub-profile.webp" width="41%" alt="Sub profile" /></a>
</p>

<p align="center">
  <a href="docs/screenshots/walkthrough/sub-stats.webp"><img src="docs/screenshots/walkthrough/sub-stats.webp" width="41%" alt="Sub stats" /></a>
  <a href="docs/screenshots/walkthrough/sub-achievements.webp"><img src="docs/screenshots/walkthrough/sub-achievements.webp" width="41%" alt="Sub achievements" /></a>
</p>

</details>

## Privacy and control

Detection runs on-device. Paired devices exchange supported data over encrypted peer connections. A relay can carry the encrypted traffic when a direct connection is unavailable. Pending changes stay on the devices until they reconnect.

The Sub can manage feature participation from their own Profile. Optional **Hardcore Mode** makes protection harder to remove and still honors those feature choices. Android controls access to Accessibility, screen capture, overlays, notifications, and Device Admin.

The optional **Device Access** feature requires Hardcore Mode, separate Sub approval, and the relevant Android permissions. Live screen sharing asks for Android consent each time. The Sub can revoke future access. [Sharing permissions and limits](docs/remote-pairing.md#device-access)

With the corresponding permissions, Device Access can share contacts, messages, notifications, apps, files and a current device status snapshot. Switching it off stops future access. Files already downloaded stay with the recipient.

<details>
<summary><strong>Settings · App Lock, Discreet Mode, notifications and diagnostics</strong></summary>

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

</details>

## Updates and troubleshooting

Stable releases are the default. Enable **Development updates** under Settings → Updates to see prereleases. Turning it off leaves your installed build in place until a newer stable build is available.

| If you see… | Check… |
| --- | --- |
| A Contract change is pending | Bring both phones online, check the last sync and wait for any artwork to arrive. Review the applied Contract on Sub. |
| A feature is unavailable | Check Sub’s participation choices in Profile and Android access in Device Setup. Update both devices if prompted. |
| Older activity or missing media | Check background sync and battery restrictions on both phones. History and images can arrive after session controls. [Offline behavior](docs/remote-pairing.md#offline-and-background-behavior) |

## Build and contribute

Use **JDK 17** and **Android SDK 35**. From the repository root, run the Gradle wrapper to test, lint and build a debug APK.

```sh
./gradlew testDebugUnitTest lintDebug assembleDebug
```

On Windows, use `gradlew.bat testDebugUnitTest lintDebug assembleDebug`. The universal debug APK is at `app/build/outputs/apk/debug/app-universal-debug.apk`.

Open pull requests against `dev`. The stable release branch is `master`. See the [contribution and release guide](AGENTS.md) for verification and versioning requirements.

## License

SubHub is distributed under the [GNU General Public License v3.0](LICENSE).
