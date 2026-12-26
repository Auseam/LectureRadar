# LectureRadar

[简体中文](README.md) · Android 8+ · App interface in Simplified Chinese

Browse talks for this week, next week or the next 30 days. Mark talks you like and check the details before adding them to your calendar.

**[Download v0.1.0 APK](https://github.com/Auseam/LectureRadar/releases/download/v0.1.0/LectureRadar-v0.1.0.apk)** · [Release notes](https://github.com/Auseam/LectureRadar/releases/tag/v0.1.0) · [Checksums](https://github.com/Auseam/LectureRadar/releases/download/v0.1.0/SHA256SUMS.txt)

**Sync requires a self-hosted service.** The APK contains no server address, live feed or credentials.

<p>
  <img src="docs/screenshots/home.png" alt="Talks before setup" width="288">
  <img src="docs/screenshots/connect.png" alt="Connection settings with a placeholder address" width="288">
</p>

Talks before setup · Connection settings with a placeholder address

## Install

Download `LectureRadar-v0.1.0.apk` to your phone and open the file. If prompted, allow this download source to install apps. You can switch that permission off afterwards.

Install the app, run your own Python service using the project guide, then enter its trusted HTTPS origin and device credential in connection settings. Choose 仅同步已有数据 to load existing events.

Sync requires a self-hosted server. The APK includes no configured server, credentials or private feeds. Try the fictional schedule on your computer first.

<details>
<summary>Verify the download and signing certificate</summary>

This app has its own release key. Android cannot update a build signed with another key in place. Preserve your existing data before considering a reinstall.

- APK SHA-256  `6e93dd0d920d5362abfc6c7e71fe20dbee5a4715a6c2aa81fa21d5a89dbf9593`
- Signing certificate SHA-256  `289248fe8e96da99e1bec8d5a3841733471df940b98d4d7667e5524883e9183c`

~~~powershell
Get-FileHash -Algorithm SHA256 .\LectureRadar-v0.1.0.apk
~~~

</details>

## Try a local event feed

The Android app is a client. Use the [matching server source](server/) with Python 3.11 or newer. In a fresh virtual environment, from the repository root, run the following commands.

~~~sh
cd server
python -m pip install -r requirements.txt
python -m unittest discover -s tests -v
python -m radar.setup_demo
python -m radar.runtime --root private/data --credentials private/credentials.json --port 8765
~~~

Setup creates a private directory with fictional talks and two random credentials. Save them securely when printed. Use the **admin** credential at `http://127.0.0.1:8765/` on the server computer. Keep the **device** credential for your phone. Do not publish this directory, console output or screenshots of credentials.

## Connect your phone

1. Place a trusted HTTPS reverse proxy inside your private network in front of the loopback service. Restrict access to your own devices. The loopback address on a phone points to the phone itself.
2. Enter the HTTPS origin and device credential in connection settings. Choose **仅同步已有数据** for stored events or **刷新** to reimport the event file. This client contains no private service address.
3. Review dates and venues before adding a verified talk to your calendar. Calendar and notification access are optional. If a talk is rescheduled or cancelled, check the source and update your calendar yourself.

## Use your own events

Stop the demo before creating a separate production directory. Run these commands from `server/`.

~~~sh
python -m radar.setup_demo --empty --directory private/production
python -m radar.runtime --root private/production/data --credentials private/production/credentials.json --port 8765
~~~

Use the sample structure for `private/production/events.json`. Supply title, institution, Beijing time, venue and a unique HTTPS announcement URL. Use `verified` only after checking the event, and `pending` otherwise. Refresh uses the institution and URL to identify repeats. Duplicate identities in a single file reject the import. Removing an input row does not retract a past entry.

This single-user service reads local JSON. It does not scrape announcement pages. Device credentials allow access to events and shared files, refreshes, scheduling changes and submissions. Keep the service off the public Internet. Back up credentials and event input separately from runtime data.

## Build the Android client

Use JDK 17 or 21 and Android SDK 34.

~~~sh
./gradlew :app:testReleaseUnitTest :app:lintRelease :app:assembleRelease
~~~

Use `.\gradlew.bat` on Windows. A local release build is unsigned.

## License

Original project work is available under [MIT](LICENSE-MIT) or [Apache-2.0](LICENSE-APACHE), at your option. See [third-party notices](THIRD_PARTY.md) for other components.
