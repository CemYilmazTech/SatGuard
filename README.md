![SatGuard — Space Data Cybersecurity](docs/images/satguard-banner.png)

# SatGuard

**Galileo reception monitoring and GNSS outage mapping · CASSINI Hackathon Bulgaria**

A boat can lose its satellite fix, or keep showing a position that looks plausible even as it drifts off course. SatGuard gives an Android user two ways to investigate those symptoms. It watches for groups of Galileo signals weakening together and checks whether the reported position and time agree with independent references. An optional USB receiver adds a second view of the sky. When users choose to share observations, the website shows where several receivers are experiencing trouble at once.

[**Open the live map**](https://cassini.cemyilmaz.tech) · [**Download the Android APK**](apk/SatGuard.apk?raw=true) · [Explore the repository](#repository-guide) · [Follow an observation](#from-receiver-to-map)

## Repository guide

| Component | Where to look | What it does |
| --- | --- | --- |
| Android phone app | [Flutter interface](lib/) · [Android receiver service](android/app/src/main/kotlin/com/satguard/app/) · [Java detection and reporting](android/app/src/main/java/com/satguard/app/) | Monitors the handset and an optional USB receiver, shows signal trends and receiver status, and raises local alerts. The live GNSS integration runs on Android. |
| ESP32 hardware | [GNSS gateway](satguard-gateway-esp32/satguard-gateway/) · [Clock and accelerometer board](satguard-gateway-esp32/satguard-rtc-accelometer/) | The gateway decodes GNSS receiver output. Its USB console feeds the phone, and a separate UART link carries satellite date and time to a second board for a hardware clock check. |
| Map website | [Browser interface](satguard-map-website/public/) · [Node.js server](satguard-map-website/server.js) · [Reporting, estimation and imagery](satguard-map-website/src/) | Accepts opt-in observations, stores them in SQLite and displays estimated outage areas on a Leaflet map. Street tiles and Copernicus Sentinel-2 imagery provide geographic context. |

## From receiver to map

```mermaid
block-beta
    columns 3
    SW["Software"] space HW["Hardware"]
    PHONE["Phone GNSS receiver"] space GNSS["External GNSS receiver"]
    blockArrowA<["Android callbacks"]>(down) space blockArrowB<["NMEA over UART"]>(down)
    APP["Android app · dashboard and alerts"] USB<["USB serial summaries"]>(left) GW["ESP32 gateway"]
    blockArrowC<["Opt-in HTTPS reports"]>(down) space blockArrowD<["GNSS date and time over UART"]>(down)
    API["Reporting API and SQLite"] space RELAY["Relay on the serial link"]
    blockArrowE<["Outage estimates"]>(down) space blockArrowF<["Switched UART"]>(down)
    MAP["Browser outage map"] space MCU["Embedded ESP32 · reads sensors and controls relay"]
    space:2 blockArrowG<["Clock via I²C · acceleration via SPI"]>(up)
    space:2 SENS["DS1307 clock and ADXL345 accelerometer"]
    space:2 EXT["Sketch options · Modbus RTU link and gyroscope"]
    classDef heading fill:#143452,stroke:#143452,color:#ffffff,font-weight:bold
    class SW,HW heading
```

### 1. Read the receiver

![Hardware](docs/images/hardware.png)

The gateway parses two NMEA sentence types. RMC supplies position, UTC and speed, which the firmware converts to a moving flag. GGA supplies the number of satellites used and HDOP, a measure of satellite geometry. Android recognises the resulting position and quality lines even when a line spans two USB packets. The USB driver also accepts raw NMEA from compatible receivers. A board summary supports fix comparison, while signal-level analysis needs a source that supplies individual satellite measurements. [Gateway parser](satguard-gateway-esp32/satguard-gateway/main/main.c) · [USB reader](android/app/src/main/kotlin/com/satguard/app/UsbReceiverManager.kt) · [Summary decoder](android/app/src/main/java/com/satguard/app/EspSummary.java)

The companion board compares GNSS time with a DS1307 real-time clock set to UTC. When the difference exceeds the configured tolerance, the firmware opens a relay on the UART link. It also reads an ADXL345 accelerometer. This clock check runs on the hardware independently of the Android detector. [Companion board firmware](satguard-gateway-esp32/satguard-rtc-accelometer/main/main.c)

### 2. Explain what changed

| What the phone observes | How SatGuard interprets it |
| --- | --- |
| Several Galileo signals weaken or disappear together | For each frequency band, the radio detector builds a baseline from earlier observations of the same satellites. With at least four baseline satellites, at least three and at least half must weaken or disappear to count as degraded reception. A sustained drop accompanied by a receiver-gain drop can trigger a **suspected interference** alert. A blocked sky can also weaken reception. |
| GNSS position or time disagrees with another source | The navigation check compares a fresh GNSS fix with an Android network-location fix, accounting for their accuracy. When a recent online time reference is available, it also compares satellite time against that reference and its uncertainty. Persistent discrepancies can raise a **possible spoofing** warning. |

Local reception monitoring works offline. The online time check and map reporting need connectivity. Alerts describe observed evidence and uncertainty. Identifying a transmitter or authenticating a navigation message would require additional evidence. [Radio detector](android/app/src/main/java/com/satguard/app/RfGuard.java) · [Navigation checks](android/app/src/main/kotlin/com/satguard/app/NavigationChecks.kt) · [Alert pipeline](android/app/src/main/kotlin/com/satguard/app/DetectorPipeline.kt)

### 3. Find a pattern across receivers

With sharing enabled, the phone shifts the reported position by roughly 20–30 metres, queues observations locally and uploads batches to `POST /v1/events`. The server deduplicates events and combines observations from the same device before estimating affected areas. Its H3 hexagon view requires three distinct devices per cell by default. The estimator uses clusters of lost receivers and the surrounding reception pattern to draw an approximate footprint. A footprint marks the area experiencing disruption. Sentinel-2 imagery helps the viewer see the terrain beneath it. [Mobile reporter](android/app/src/main/java/com/satguard/app/MapReporter.java) · [Reporting API](satguard-map-website/src/reporting.js) · [Footprint estimator](satguard-map-website/src/jamming.js)

## Try the demo

**Explore the hosted map.** Open the [SatGuard map](https://cassini.cemyilmaz.tech) and select **Run the test**. A simulated outage builds around the Technical University of Gabrovo, holds and then recedes. Watch the healthy, degraded and lost receiver dots alongside the estimated footprint as the map updates every five seconds.

**Try the app on Android.** On your phone, [download SatGuard.apk](apk/SatGuard.apk?raw=true), open the downloaded file and tap **Install**. If Android asks for permission to install from your browser or file manager, allow it for this installation. Open SatGuard. Grant the requested monitoring permissions and start monitoring. Open **Simulated attacks and false-alarm checks** and compare an interference scenario with a false-alarm scenario. The replay feeds synthetic readings through the same dashboard, alert log and notification path used in live monitoring.

### Run from source

**Website.** From the repository root, start the server with Node.js 24 or later.

```sh
cd satguard-map-website
npm ci
node server.js
```

Open [the local map](http://127.0.0.1:3000). The street-map demo runs without API credentials. Fetching fresh Sentinel-2 imagery requires `CDSE_CLIENT_ID` and `CDSE_CLIENT_SECRET` in the server environment.

**Android.** With Flutter, the Android SDK and a connected Android phone, run these commands from the repository root.

```sh
flutter pub get
flutter run
```

To inspect the detector directly on a computer with a JDK, run `sh validation/run-detection-scenarios.sh`. [Replay controls](lib/gnss/detector_demo.dart) · [Validation scenarios](validation/DetectionScenarios.java)

![Gabrovo banner](docs/images/gabrovo_banner.png)
