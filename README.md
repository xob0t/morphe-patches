# xob0t Morphe Patches

Personal Morphe patches for Android apps.

## Import

1. Install the Morphe app from [morphe.software](https://morphe.software/).
2. Open [this link](https://morphe.software/add-source?github=xob0t/morphe-patches) on Android to add this source.

## Patches

<!-- PATCHES_START EXPANDED -->
> **[v1.17.2](https://github.com/xob0t/morphe-patches/releases/tag/v1.17.2)**&nbsp;&nbsp;•&nbsp;&nbsp;`main`&nbsp;&nbsp;•&nbsp;&nbsp;25 patches total
<details open>
<summary>📦 Avito&nbsp;&nbsp;•&nbsp;&nbsp;8 patches</summary>
<br>

**🎯 Supported versions:**

| 240.0 | 239.1 | 238.5 | 238.0 | 237.5 | 236.6 | 236.1 | 235.5 | 235.1 | 234.5 | 234.0 | 233.5 | 233.1 | 232.0 | 231.5 | 231.0 | 230.5 | 230.0 | 229.1 |
| :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |

| 💊&nbsp;Patch | 📜&nbsp;Description | ⚙️&nbsp;Options |
|----------|----------------|-----------|
| [AMOLED dark theme](#amoled-dark-theme) | Makes dark-theme page, app navigation and system bars pure black (AMOLED) while keeping elevated cards, sheets and controls gray so their boundaries remain visible. |  |
| [Block listings](#block-listings) | Hides Avito offers from blacklisted adverts or sellers and adds a blacklist manager (import/export compatible with the Ave Blacklist extension). |  |
| [Disable telemetry](#disable-telemetry) | Disables Avito first-party clickstream analytics and Avito's direct Adjust telemetry wrapper. |  |
| [Disable update prompts](#disable-update-prompts) | Prevents Avito's force-update screen opener from launching update screens. Toggleable in Настройки Morphe. |  |
| [Hide professional sellers](#hide-professional-sellers) | Adds a maximum seller review count to Avito search filters and hides or dims offers from sellers above that limit. |  |
| [Morphe settings](#morphe-settings) | Adds a "Настройки Morphe" entry to Avito's settings that hosts the configuration for the other Morphe patches. |  |
| [Remove ads](#remove-ads) | Disables Avito ads by removing ad SDK entry points and short-circuiting commercial banner loading. |  |
| [UI tweaks](#ui-tweaks) | Optional interface tweaks, each toggleable in Настройки Morphe: single-row home categories, hide the "Подписки" tab in Избранное, hide installments (Рассрочка) and the "Спросите у продавца" block on offers, expand descriptions by default (no "Читать далее"), hide reserved offers and offer recommendations, hide profile raffle, referral, Avito Pro and offers-carousel promos, optionally hide profile sections (recommendations, tools, services, jobs, charity), and hide the Avi assistant tab in the bottom navigation. |  |

</details>

<details open>
<summary>📦 TBank&nbsp;&nbsp;•&nbsp;&nbsp;2 patches</summary>
<br>

**🎯 Supported versions:**

| 8.9.1 | 8.8.1 | 8.7.1 | 8.7.0 | 8.6.0 | 8.4.2 | 8.3.0 | 8.2.3 | 8.2.1 | 8.1.0 | 8.0.0 | 7.40.1 | 7.39.0 |
| :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |

| 💊&nbsp;Patch | 📜&nbsp;Description | ⚙️&nbsp;Options |
|----------|----------------|-----------|
| [Bypass anti-tamper](#bypass-anti-tamper) | Stubs TBank's native RASP executor calls and neutralizes tamper flag reporting. |  |
| [Remove TBank ads](#remove-tbank-ads) | Removes TBank stories and promotional surfaces. |  |

</details>

<details open>
<summary>📦 Ozon&nbsp;&nbsp;•&nbsp;&nbsp;1 patch</summary>
<br>

**🎯 Supported versions:**

| 19.49.1 | 19.48.1 | 19.47.0 | 19.46.0 | 19.45.0 | 19.44.0 | 19.42.0 | 19.41.0 | 19.40.1 | 19.40.0 | 19.39.0 | 19.38.2 | 19.38.0 | 19.37.0 | 19.36.1 | 19.36.0 | 19.35.0 | 19.34.0 | 19.33.1 | 19.32.0 | 19.31.0 | 19.30.0 | 19.29.0 | 19.28.0 | 19.27.0 |
| :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |

| 💊&nbsp;Patch | 📜&nbsp;Description | ⚙️&nbsp;Options |
|----------|----------------|-----------|
| [Remove Ozon ads](#remove-ozon-ads) | Removes Ozon ad widgets, banner carousels, video ads, and PDP promo blocks. | • Hide recommendation grids |

</details>

<details open>
<summary>📦 Wildberries&nbsp;&nbsp;•&nbsp;&nbsp;1 patch</summary>
<br>

**🎯 Supported versions:**

| 7.9.5001-rustore | 7.9.5001 | 7.9.4002-rustore | 7.9.4002 | 7.9.3001-rustore | 7.9.3001 | 7.9.2001-rustore | 7.9.2001 | 7.9.1000-rustore | 7.9.1000 | 7.9.0000-rustore | 7.9.0000 | 7.8.9001-rustore | 7.8.9001 | 7.8.8001-rustore | 7.8.8001 | 7.8.6001-rustore | 7.8.6001 | 7.8.5002-rustore | 7.8.5002 | 7.8.4001-rustore | 7.8.4001 | 7.8.3002-rustore | 7.8.3002 | 7.8.2002-rustore | 7.8.2002 | 7.8.1002-rustore | 7.8.1002 | 7.8.0002-rustore | 7.8.0002 | 7.7.9003-rustore | 7.7.9003 | 7.7.8001-rustore | 7.7.8001 | 7.7.7001-rustore | 7.7.7001 | 7.7.6003-rustore | 7.7.6003 | 7.7.5003-rustore | 7.7.5003 | 7.7.4003-rustore | 7.7.4003 | 7.7.3001-rustore | 7.7.3001 | 7.7.2001-rustore | 7.7.2001 |
| :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |

| 💊&nbsp;Patch | 📜&nbsp;Description | ⚙️&nbsp;Options |
|----------|----------------|-----------|
| [Remove Wildberries ads](#remove-wildberries-ads) | Removes Wildberries banners, WB Brands/Resale/Travel promos, raffle badges, promo headers, product recommendations, and lottery popups. | • Hide recommendation grids |

</details>

<details open>
<summary>🌐 Universal&nbsp;&nbsp;•&nbsp;&nbsp;13 patches</summary>
<br>

| 💊&nbsp;Patch | 📜&nbsp;Description | ⚙️&nbsp;Options |
|----------|----------------|-----------|
| [Disable Adjust](#disable-adjust) | Disables Adjust attribution manifest entry points. |  |
| [Disable AppMetrica](#disable-appmetrica) | Disables AppMetrica and legacy Yandex Metrica SDK entry points. |  |
| [Disable AppsFlyer](#disable-appsflyer) | Disables AppsFlyer install referrer and attribution manifest entry points. |  |
| [Disable Firebase telemetry](#disable-firebase-telemetry) | Disables Firebase telemetry collection flags and DataTransport sender entry points. |  |
| [Disable Google Analytics](#disable-google-analytics) | Disables legacy Google Analytics manifest entry points. |  |
| [Disable MyTracker](#disable-mytracker) | Disables MyTracker manifest entry points. |  |
| [Disable RuStore metrics](#disable-rustore-metrics) | Disables RuStore metrics manifest entry points. |  |
| [Disable Sentry telemetry](#disable-sentry-telemetry) | Disables Sentry telemetry by turning off SDK auto-init and clearing the DSN. |  |
| [Disable freeRASP](#disable-freerasp) | Disables the freeRASP mobile security SDK startup. |  |
| [Spoof USB debugging status](#spoof-usb-debugging-status) | Spoofs USB debugging and related developer settings through common Android APIs. |  |
| [Spoof VPN status](#spoof-vpn-status) | Spoofs VPN state through common Android network APIs. |  |
| [Spoof emulator status](#spoof-emulator-status) | Spoofs emulator state through common Build, QEMU file, command, and system property checks. |  |
| [Spoof install source](#spoof-install-source) | Spoofs package installer checks to report Google Play as the install source. |  |

</details>

<!-- PATCHES_END -->

## Usage

Add this repository as a remote patch source in Morphe:

```text
https://github.com/xob0t/morphe-patches
```

Or use the raw bundle metadata URL:

```text
https://raw.githubusercontent.com/xob0t/morphe-patches/main/patches-bundle.json
```

## License

GPLv3. See [LICENSE](LICENSE).
