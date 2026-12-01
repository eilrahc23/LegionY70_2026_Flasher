# Legion Y70 (2026) Fastboot Toolkit (Android)

Native Android (Kotlin) USB-Host Fastboot Flasher para sa **Lenovo Legion Y70 (2026)** (`avr` / `avr_cn` / `avr_g`) via USB-C OTG — walang PC na kailangan.

<p align="center">
  <a href="https://github.com/eilrahc23/LegionY70_2026_Flasher/releases/latest/download/Legion_Y70_Flasher.apk">
    <img src="https://img.shields.io/badge/Download-Legion__Y70__Flasher.apk-129444?style=for-the-badge&logo=android&logoColor=white" alt="Download APK" />
  </a>
  <a href="https://github.com/eilrahc23/LegionY70_2026_Flasher/releases/latest">
    <img src="https://img.shields.io/badge/View-Latest%20Release-0076D2?style=for-the-badge&logo=github&logoColor=white" alt="Latest Release" />
  </a>
</p>

> **NOT FOR SALE** — Free community toolkit. Firmware mirror credits: **lolinet (Chen Feng Zhi Lei & Erfan Abdi)**.

---

## Features

* **Phone-to-Phone Fastboot Flashing (USB-C OTG):** Diretsong pag-flash ng stock `flashfile.xml` ROMs gamit ang host Android phone.
* **Built-in lolinet Firmware Downloader:** Diretsong pag-download ng official firmware para sa **China (`RETCN`)** at **Global (`RETAIL`, `RETEU`, `RETIN`, `TELEU`)** channels.
* **Fast Multi-Threaded `.ZIP` Extractor:** Mabilis na extraction na may real-time byte progress, **Cancel** button (with auto-cleanup), optional `.ZIP` deletion, at auto-load ng `flashfile.xml`.
* **MD5 Integrity Check:** Awtomatikong nagve-verify ng MD5 hash ng bawat partition file bago mag-flash.
* **Smart Flash Modes & Carrier Config:** May *Smart Auto-Detect*, *Safe Skip* (`gpt.bin` & `bootloader.img`), at *Flash All*, kasama ang 1-tap `oem config carrier` switcher.
* **ARB Relock Safety Guard:** Nagche-check ng bootloader/OS hash match, `verity-state`, at local serial ARB history (`device_arb_history.json`) bago payagan ang `flashing lock`.
* **Bootloader Unlock Helper:** 1-tap clean **Copy Unlock Data** at direct shortcut sa Motorola Bootloader Unlock Portal.
* **Always-Visible Console & Background Protection:** Docked smooth-scrolling log window, live Foreground Service notification, at WakeLock para hindi maputol ang download, extraction, o flashing.
* **Public Storage & In-App Updates:** Lahat ng files ay naka-save sa `/Download/LegionY70_Toolkit/` (`FIRMWARE` at `Logs`) na may 1-tap **Folder** shortcut at **Updates** checker.

---

## Requirements

1. Host Android phone (Android 8.0 / API 26 or higher) na may **USB OTG** support.
2. Reliable **USB-C to USB-C** data cable (o USB-C OTG adapter).
3. **All Files Access** permission para ma-save ang firmware at logs sa `/Download/LegionY70_Toolkit/`.

---

## Quick Start

1. I-download at i-install ang **[Legion_Y70_Flasher.apk](https://github.com/eilrahc23/LegionY70_2026_Flasher/releases/latest/download/Legion_Y70_Flasher.apk)**.
2. Buksan ang app at i-allow ang **All Files Access** at **Notifications**.
3. I-boot ang target Legion Y70 (2026) sa **Fastboot Mode** at ikonekta via USB-C OTG.
4. I-tap ang **Connect Fastboot USB Device**, pumili o mag-download ng firmware, at i-tap ang **START FLASHING FIRMWARE**.

---

## Disclaimer

Flashing firmware and unlocking/relocking bootloaders carry inherent risks. Always verify your device's Anti-Rollback (ARB) status before locking the bootloader. Use at your own risk.

## App Preview

<p align="center">
  <img src="docs/app-screenshot.png" alt="Legion Y70 (2026) Fastboot Toolkit UI" width="360" />
</p>