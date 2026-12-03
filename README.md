# Mترجمه (Mtarjma)

Translates any text on the screen **in place**: the Arabic text replaces the original with the same size, colour and background, so the page looks as if it was written in Arabic.

## How it works
- Accessibility service: its overlay is a trusted window, so touches pass through and you can scroll normally.
- `takeScreenshotOfWindow` (Android 14+) captures the app without our own overlay, so there is no feedback loop.
- ML Kit OCR (Latin script) and ML Kit on-device translation. Language models are downloaded when the app is first opened.
- A tiny dot on the screen edge toggles translation. While it is on, translation follows you as you scroll or flip pages.

## Install
Download `Mtarjma.apk` from **Releases**, install it, open the app, wait for the language files, then enable the service in Accessibility settings (if the option is greyed out: App info > menu > Allow restricted settings).

OCR cannot read Arabic source text (ML Kit limitation); it translates Latin-script languages into Arabic.
