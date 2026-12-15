# WandDash

Smart Home Dashboard fürs Fire Tablet: Govee (Cloud API und Bluetooth), Tapo (lokal, KLAP) und Tuya/Smart Life Steckdosenleisten (lokal, 3.3 bis 3.5).

Jeder Push auf `main` baut die App über GitHub Actions. Ist `versionCode` in `app/build.gradle` neu, entsteht ein Release `v<versionCode>`, und die App auf dem Tablet bietet das Update an.

Zugangsdaten (API Keys, Passwörter) stehen nicht im Code, sie werden nur auf dem Tablet gespeichert.
