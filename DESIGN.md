# Design

<!-- impeccable:design-schema 1 -->

## Direction
Material 3 Expressive with Material You dynamic color. Native Android cues: tonal surfaces instead of raised cards, oversized rounded shapes, bold system-font headlines, pill controls, expressive motion. Wallpaper-derived color scheme in both light and dark themes.

## Color
Dynamic light/dark schemes (`dynamicLightColorScheme` / `dynamicDarkColorScheme`) on Android 12+, with a static blue-toned Material 3 fallback. Color roles only — no raw hex in screens.

## Typography
Roboto system font via the Material 3 type scale, tuned toward Expressive: bold `headlineLarge`/`headlineMedium`/`titleLarge`, medium body, semibold labels.

## Shape & Surface
- `extraLarge` 32dp for hero cards and large containers
- `large` 24dp for list cards
- `medium` 16dp for inner surfaces
- `small` 12dp / `extraSmall` 8dp for chips and accents
- Tonal roles: `surfaceContainerLow` / `surfaceContainerHigh`, `primaryContainer`, `secondaryContainer`.

## Components
- Large/Top app bars for screen context.
- One large primary "Send" action card on Home; Discoverable as a tonal switch card with state color.
- Settings grouped into tonal cards with standard Material switches and outlined fields; filled icon for Save.
- Share picker: live device cards with tonal avatar, leading device icon, trailing favorite star; progress state while scanning.
- Motion: `MaterialExpressiveTheme` with `MotionScheme.expressive()`, animate color changes for receive state.

## OS integration
- Edge-to-edge with system bar insets.
- DayNight Material 3 activity theme.
- Dynamic color, monochrome app icon already present.
- Android share target / Direct Share shortcuts / optional LSPosed live targets.

## Constraints
No web CSS-style visual flourishes; use Material components and roles. Keep behavior and existing strings; add new copy only when needed.
