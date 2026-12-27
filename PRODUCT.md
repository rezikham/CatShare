# Product

<!-- impeccable:product-schema 1 -->

## Platform

android

## Users
Android phone owners sharing files, photos and text with nearby devices, including phones from other 互传联盟 brands (Xiaomi/MiShare, OPPO/OShare, vivo, realme Share) and Linux PCs running catshare-linux.

## Product Purpose
CatShare is a third-party implementation of the Chinese 互传联盟 (Mutual Transfer Alliance) protocol. It lets a phone send and receive files over Bluetooth LE + Wi-Fi Direct without an account, cloud or internet connection, and interoperates across brands. Success means a share takes a few taps and reaches the right nearby device reliably.

## Positioning
Works on any Android device — including stock/AOSP and non-Chinese ROMs — with the same cross-brand discovery and transfer protocol as the vendor apps, plus a Linux companion and direct integration with the Android share sheet.

## Operating Context
Users share files frequently from the file manager, gallery and other apps; transfers happen in bursts over Wi-Fi Direct or a shared LAN while the phone stays usable. Most users never open the app directly: they use the system share sheet, the Quick Settings tile for receiving, or the app's send button. Rooted devices with LSPosed/Vector get live nearby devices in the share sheet; unrooted devices get favorite/recent device chips plus the in-app picker.

## Capabilities and Constraints
- Send files/text via the system share sheet, in-app file picker, or Direct Share device chips.
- Receive while discoverable via a foreground service / Quick Settings tile, with accept/reject notifications.
- Shizuku or a manually configured MAC address for vendor-compatible transfers; optional log sharing from failure notifications.
- No root required for core features; the share-sheet hook is optional and only active when enabled in an Xposed manager.
- Material 3 Expressive, Material You dynamic color, edge-to-edge, light/dark theme.

## Brand Commitments
Material You dynamic color and Material 3 Expressive components/shapes/motion are an explicit requirement. Interface should feel like a native Android system utility, not a branded destination.

## Evidence on Hand
Existing source under app/ (Kotlin + Jetpack Compose), screenshots of the app and share sheet in the conversation.

## Product Principles
- Get out of the way: sharing starts from the OS share sheet or one clear action.
- Trustworthy system feel: follow Android/Material conventions and insets.
- Cross-brand: every 互传联盟 receiver is a first-class target.
- Optional power features; never required for basic transfers.

## Accessibility & Inclusion
Standard Material touch targets (48dp), dynamic font scale, light/dark contrast via Material color roles.

<!-- Note: PRODUCT.md inferred from the existing codebase and the user's brief
("Material 3 Expressive / Material You / more integrated with the OS") because no
structured interview was requested; correct any inaccurate assumption. -->
