<p align="center"><img src="docs/brand/subhub-hero.jpg" width="100%" alt="SubHub" /></p>

<p align="center">
  <strong>One Contract. Two sides of the evening.</strong><br/>
  SubHub is an Android app for Dom/Sub partners. Agree on phone limits, set routines,<br/>
  and decide together what earns a little more time.
</p>

<p align="center">
  <a href="https://github.com/nyxbydesign/SubHub/releases/latest"><strong>Download for Android</strong></a> ·
  <a href="#friday-after-dark">Friday demo</a> ·
  <a href="#get-started">Setup</a> ·
  <a href="docs/screenshots/walkthrough/README.md">Screen gallery</a> ·
  <a href="#updates-and-development">Build</a>
</p>

## Friday after dark

**Mira** (Dom) and **Kit** (Sub) have a date with a meteor shower. Kit wants enough browser time to check the cloud cover without losing the evening to scrolling. They agree on two daily limits and a way to earn extra minutes.

The people, schedule and ledger below are fictional. The illustration shows minutes used. The Android screenshots come from a separate demo pair with sample data.

![At 20:40 Kit has used 12 of 20 Chrome minutes and 3 of 10 Play Store minutes. Two approvals brought the balance to 60 Points.](docs/brand/friday.svg)

### 18:00 · Set the Contract

Mira opens **Subs → Kit → Contract** and picks individual allowances. Kit checks the applied rules on Sub. Chrome has 20 minutes and Google Play Store has 10. Unused store minutes stay with the store. A shared allowance would let either app draw from the same pool.

<p align="center">
  <a href="docs/screenshots/walkthrough/dom-contract.webp"><img src="docs/screenshots/walkthrough/dom-contract.webp" alt="Dom Contract on the paired Android emulator" width="38%" /></a>
  &nbsp;
  <a href="docs/screenshots/walkthrough/sub-overview.webp"><img src="docs/screenshots/walkthrough/sub-overview.webp" alt="Sub Overview showing the paired Dom and an inactive session" width="38%" /></a>
</p>

### 19:00 · Pack for the hill

Mira adds a one-time task alongside Kit’s usual Friday routine. Kit opens **Tasks** to see the instructions and reward. Here’s their evening at 20:40.

| Due | Task | Kit’s submission | Mira’s review | Earned |
| --- | --- | --- | --- | ---: |
| 19:15 | Water the balcony herbs · daily | “Basil watered. Mint still damp.” | Approved | +5 |
| 20:30 | Pack the telescope · once | Photo of the tripod and lens case | Approved | +10 |
| 21:00 | Evening check-in · Fridays | “North gate, red torch, two mugs.” | Pending | 0 |
| 23:30 | Put the kit away · once | Waiting until they get home | — | 0 |

<p align="center">
  <a href="docs/screenshots/walkthrough/sub-tasks.webp"><img src="docs/screenshots/walkthrough/sub-tasks.webp" alt="Sub Tasks with the example evening check-in pending review" width="32%" /></a>
  <a href="docs/screenshots/walkthrough/dom-task-review.webp"><img src="docs/screenshots/walkthrough/dom-task-review.webp" alt="Dom reviewing the example task with a photo and text submission" width="32%" /></a>
  <a href="docs/screenshots/walkthrough/sub-journal.webp"><img src="docs/screenshots/walkthrough/sub-journal.webp" alt="An example Journal entry with its Share with Dom switch off" width="32%" /></a>
</p>

**Where the 60 Points came from**
Kit started with 45. The two approvals added 15. The check-in is worth another 5 once approved. Each approved occurrence pays once, even if the phones sync again. [How scheduling and review work](docs/tasks.md)

### 20:45 · Spend or save?

Mira has priced **10 extra minutes of Chrome** at **20 Points** in the shop. Kit has 8 minutes left. If Kit buys and uses the reward now, the balance drops to **40 Points** and Chrome has **18 minutes** left for the day. Kit saves the Points and downloads the sky map instead.

### 23:10 · Choose what to share

Both workspaces have a **Journal** for text, voice notes and attachments. Kit makes two entries and shares just one.

> **Shared with Mira** · “Three meteors before the tea went cold. Next Friday, bring the wide lens.”
>
> **Private** · “Eight minutes was plenty once I had the map. Try fifteen tomorrow.”

<p align="center"><img src="docs/brand/subhub-divider.svg" width="100%" alt="" /></p>

## Get started

1. Install SubHub on **Android 8.0 or newer**. Choose the `-universal.apk` file if you’re unsure which APK to use. Each release includes SHA-256 checksums.
2. Choose **Dom**, **Sub**, or **Both**. Choosing Both gives you separate workspaces on one device and asks you to set a PIN for switching from Sub to Dom.
3. On Dom, open **Subs → Add Sub**. On Sub, choose **Pair with Dom** during setup or under **Settings → Keyholder**. Compare fingerprints on both devices and approve the pair. [Pairing and recovery](docs/remote-pairing.md)
4. Open the selected Sub’s **Contract** on Dom to configure the rules. Review the applied Contract on Sub and grant the Android access needed by the features you use.

On separate phones, check the applied Contract after a change. If a phone is offline, the update can still be waiting to sync.

## Inside the Contract

<p align="center">
  <a href="docs/screenshots/walkthrough/sub-contract.webp"><img src="docs/screenshots/walkthrough/sub-contract.webp" alt="Sub Contract with two distinct daily app allowances" width="32%" /></a>
  <a href="docs/screenshots/walkthrough/dom-censor.webp"><img src="docs/screenshots/walkthrough/dom-censor.webp" alt="Paired Censor editor with separate appearance, capture, and filter controls" width="32%" /></a>
  <a href="docs/screenshots/walkthrough/dom-wallet.webp"><img src="docs/screenshots/walkthrough/dom-wallet.webp" alt="Dom Wallet controls for spending caps and paid pause" width="32%" /></a>
</p>

- **Censor** detects explicit images and text on the device and draws a configurable overlay. Choose detection rules, capture settings, and how the overlay looks.
- **Atmosphere** opens from Contract. Whispers, Popup Storm, and Gagging share one page. Whispers opens first, and the open panel shows its controls directly. The Sub’s consent determines which features the Dom can edit.

<details>
<summary>Keyboard and payment settings</summary>

- **SubHub Keyboard** settings are in global Settings. Preview changes to suggestions, English and German dictionaries and layouts, clipboard shortcuts, key sizing, and colors. Preferences apply only on the current phone and do not change a paired Gag contract. Turn Clipboard history off to stop the keyboard from collecting recent clips; Android's own clipboard and prior pins are not cleared.
- **Wallet** handles optional Tributes and spending caps. The Wallet records assessed Tributes separately from completed PayPal payments. Auto-Pay during permanent sessions requires separate local consent. [Wallet and Tributes](docs/paypal-penance.md) · [PayPal setup](docs/paypal-setup.md)

</details>

**Points and Tributes are separate.** The Friday example uses Points only. Open **Profile** to review activity, statistics and achievements.

## Privacy and control

Detection runs on-device. Paired devices exchange supported data over encrypted peer connections. A relay can carry the encrypted traffic when a direct connection is unavailable. Pending changes stay on the devices until they reconnect.

The Sub can manage feature participation from their own Profile. Optional **Hardcore Mode** makes protection harder to remove and still honors those feature choices. Android controls access to Accessibility, screen capture, overlays, notifications, and Device Admin.

The optional **Device Access** feature requires Hardcore Mode, separate Sub approval, and the relevant Android permissions. Live screen sharing asks for Android consent each time. The Sub can revoke future access. [Sharing permissions and limits](docs/remote-pairing.md#device-access)

## Updates and development

Stable releases are the default. Turn on **Development updates** in Settings → Updates to see prereleases. Release cards start expanded. With Development updates on, stable cards start collapsed. When you turn Development updates off, the installed build stays in place until a newer stable build is available. Upgrades preserve applied settings and artwork from remote-enabled SubHub 0.6.5 builds onward.

Build with JDK 17 and Android SDK 35. Run `./gradlew testDebugUnitTest lintDebug assembleDebug` from the repository root. On Windows, use `gradlew.bat`. The universal debug APK is under `app/build/outputs/apk/debug/`.

Open changes against `dev` for prereleases. `master` is the stable release branch. [Build and release guidance](AGENTS.md) · [Architecture](docs/architecture.md) · [License](LICENSE)
