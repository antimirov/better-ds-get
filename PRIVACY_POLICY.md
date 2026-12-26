# Privacy Policy — Better Download Station Client

**Effective Date:** December 26, 2026  
**Developer:** Yevgen Antymyrov  
**Contact:** android@antimirov.net  

Better Download Station Client is an open-source, independent Android client for managing downloads on your own self-hosted Synology NAS (Download Station). Your privacy is respected by design: **the app does not collect, sell, or share any personal data with the developer or third-party advertisers.**

## 1. Data Stored on Your Device
To connect to your NAS and preserve your session, the app stores the following information **locally on your device only**:
- Your NAS URL or QuickConnect ID and account username
- Your NAS password and session token (encrypted at rest using the Android Keystore)
- Trust-on-first-use (TOFU) TLS certificate fingerprints for self-signed NAS certificates
- Recent download destination folders and basic task status snapshots for download-completion notifications

This credential file is explicitly excluded from Android cloud backups and device-to-device transfers. You can erase all stored credentials at any time by logging out or clearing the app's storage in Android Settings.

## 2. Network Communications
The app communicates **only** with:
- **Your own NAS** (the IP address, domain, or QuickConnect relay you configure) to list, add, pause, resume, or remove download tasks and run searches on your NAS.
- **Synology QuickConnect directory (`global.quickconnect.to`)**, *only* if you choose to connect using a QuickConnect ID instead of a direct IP/domain.

Peer and tracker country flags are resolved **100% offline** using an IP-to-country database bundled inside the app (no peer/tracker IPs are sent to external geolocation services).

## 3. Analytics, Ads, and Third-Party SDKs
- **No analytics or crash-reporting SDKs**
- **No advertising networks or tracking identifiers**
- **No developer-operated backend servers**

## 4. Permissions Used
- **Internet (`INTERNET`)**: Required to communicate with your NAS (and QuickConnect, if enabled).
- **Notifications (`POST_NOTIFICATIONS`) & Foreground Service (`FOREGROUND_SERVICE_DATA_SYNC`)**: Used to display a live download speedometer notification while active downloads are running and to alert you when downloads complete or fail.
- **Read External Storage (`READ_EXTERNAL_STORAGE`, Android 12 and below only)**: Used only when you choose to open a `.torrent` file from device storage.

## 5. Children's Privacy
This app is a technical utility for NAS owners and is not directed to children under 13. We do not knowingly collect any personal information from anyone.

## 6. Changes to This Policy
If this policy is updated, the revised version will be posted in the project repository with an updated effective date.

## 7. Contact
If you have questions about this Privacy Policy, please contact **android@antimirov.net**.
