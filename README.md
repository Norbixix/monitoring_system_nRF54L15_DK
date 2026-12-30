# Sensor Monitor | nRF54L15 DK

[English](#english) · [Polski](#polski) · [License](#license)

**Sensor Monitor** is a prototype remote monitoring system developed as an engineering thesis project. It combines a battery-powered module built on the Nordic nRF54L15 DK with an Android phone acting as a BLE-to-Wi-Fi gateway to Microsoft Azure. To conserve energy, the module takes a photo and records an 8 × 8 distance map when the motion sensor stops detecting movement. Comparing successive recordings helps users see what changed in the monitored area.

**Sensor Monitor** to prototyp systemu zdalnego monitorowania opracowany w ramach pracy inżynierskiej. Bateryjny moduł zbudowany na płytce Nordic nRF54L15 DK przesyła dane przez BLE do smartfona z Androidem, który pełni funkcję bramy Wi-Fi i może przekazywać dane do chmury Microsoft Azure. Aby ograniczyć zużycie energii, moduł wykonuje zdjęcie i rejestruje mapę odległości 8 × 8 dopiero wtedy, gdy czujnik przestaje sygnalizować ruch. Porównanie kolejnych zapisów pozwala ocenić, co zmieniło się w obserwowanym obszarze.

| Before / Przed | After / Po |
| :---: | :---: |
| [![Photo and distance map before the change](images/before.png)](images/before.png) | [![Zdjęcie i mapa odległości po zmianie](images/after.png)](images/after.png) |

## English

The phone stores events locally. You can try the system without a cloud account.

### First measurement

1. **Hardware.** Connect the HC-SR501, Pololu VL53L5CX and Arducam Mega 3 MP as shown in the [wiring table](#hardware). Set VDD:IO to 3.3 V and disconnect VCOM0, VCOM1, hardware flow control and external memory in Board Configurator. Use a common ground. Never apply 5 V to GPIO.
2. **Firmware.** Connect the DK over USB and run the [build commands](#firmware) in an nRF Connect SDK v3.4.0 terminal.
3. **Android.** Open [android-app](android-app) in Android Studio with SDK Platform 37. Run it on an Android 12+ phone. Enable Bluetooth and allow nearby device access.
4. **Capture.** Tap **Szukaj płytki**, select **nRF54L15**, then step out of view. Once the PIR output stays low for two seconds, check **Kamera** for the photo, **ToF 8×8** for distances and **Zdarzenia** for history.

The app interface is in Polish. The prototype accepts one BLE connection at a time and does not require pairing to receive data. Use it in a controlled environment.

[Optional Azure setup and desktop viewer](#azure)

## Polski

Telefon zapisuje zdarzenia lokalnie. Do pierwszego pomiaru nie potrzebujesz konta w chmurze.

### Pierwszy pomiar

1. **Sprzęt.** Podłącz HC-SR501, Pololu VL53L5CX i Arducam Mega 3 MP zgodnie z [tabelą połączeń](#hardware). W Board Configurator ustaw VDD:IO na 3,3 V i odłącz VCOM0, VCOM1, sprzętową kontrolę przepływu oraz pamięć zewnętrzną. Połącz masy modułów. Nie podawaj 5 V na GPIO.
2. **Płytka.** Podłącz zestaw przez USB i wykonaj [polecenia kompilacji i programowania](#firmware) w terminalu nRF Connect SDK v3.4.0.
3. **Telefon.** Otwórz [android-app](android-app) w Android Studio z SDK Platform 37. Uruchom aplikację na telefonie z Androidem 12 lub nowszym. Włącz Bluetooth i zezwól na dostęp do urządzeń w pobliżu.
4. **Pomiar.** Wybierz **Szukaj płytki**, a następnie **nRF54L15**. Odsuń się od czujnika. Gdy sygnał PIR pozostanie w stanie niskim przez dwie sekundy, sprawdź zakładki **Kamera**, **ToF 8×8** i **Zdarzenia**.

Prototyp obsługuje jeden telefon jednocześnie. Odbiór danych nie wymaga parowania BLE, dlatego korzystaj z urządzenia w kontrolowanym otoczeniu.

[Opcjonalna konfiguracja chmury i podgląd na komputerze](#azure)

## Hardware

| Module / Moduł | [GPIO](peripheral_lbs/hardware.overlay) |
| --- | --- |
| HC-SR501 | OUT: P0.02 |
| VL53L5CX (Pololu 3417) | SCL: P1.04, SDA: P1.05 |
| Arducam Mega 3 MP | SCK: P2.01, MOSI: P2.02, MISO: P2.04, CS: P2.06 |

## Firmware

[Source code / Kod źródłowy](peripheral_lbs) · Zephyr RTOS · nRF Connect SDK v3.4.0

```sh
cd peripheral_lbs
west build -b nrf54l15dk/nrf54l15/cpuapp/ns -d build .
west flash -d build
```

## Enclosure / Obudowa

| Exterior / Widok zewnętrzny | Interior / Wnętrze |
| :---: | :---: |
| [![Enclosure](images/enclosure.png)](images/enclosure.png) | [![Wnętrze obudowy](images/interior.png)](images/interior.png) |

[FreeCAD · Astra v0.2](enclosure/Astra.FCStd) · [STL · 15 parts / 15 części](enclosure/STL)

Open the assembly in FreeCAD. For printing, import each STL file once into your slicer (millimetres, 100% scale). The parts are already oriented for printing.

Model złożenia otworzysz w programie FreeCAD. Do druku wczytaj każdy plik STL po jednym razie w programie do przygotowania wydruku (milimetry, skala 100%). Części są już ustawione w orientacji do druku.

## Azure

<details>
<summary>English · Cloud setup and desktop viewer</summary>

1. Create a private `events` container in Azure Blob Storage and a Python 3.12 Function App. Enable its system-assigned managed identity and grant it **Storage Blob Data Contributor** on the container.
2. Set `EVENT_STORAGE_URL` to `https://<account>.blob.core.windows.net` in the Function App. Sign in with Azure CLI and run `func azure functionapp publish <app-name>` from [azure-backend](azure-backend) using Azure Functions Core Tools.
3. In the phone's cloud settings, enter `https://<app-name>.azurewebsites.net/api/ingest` and the ingest function key. Keep keys private. Use a separate function key for reading events.
4. To view downloaded JSON files, run the commands below from **azure-backend** with Python 3.12 and Tkinter. For remote downloads, replace APP, GATEWAY_UUID and EVENT_ID with your app name, gateway folder name and event ID from the listing. The script prompts for the read key.

</details>

<details>
<summary>Polski · Konfiguracja chmury i podgląd na komputerze</summary>

1. Utwórz prywatny kontener `events` w Azure Blob Storage i aplikację Azure Functions dla Pythona 3.12. Włącz tożsamość zarządzaną przypisaną przez system i nadaj jej rolę **Storage Blob Data Contributor** dla kontenera.
2. Ustaw `EVENT_STORAGE_URL` na `https://<konto>.blob.core.windows.net` w konfiguracji funkcji. Zaloguj się przez Azure CLI i uruchom `func azure functionapp publish <nazwa-aplikacji>` w [azure-backend](azure-backend), korzystając z Azure Functions Core Tools.
3. W ustawieniach chmury na telefonie wpisz `https://<nazwa-aplikacji>.azurewebsites.net/api/ingest` i klucz funkcji ingest. Nie publikuj kluczy. Do odczytu używaj osobnego klucza funkcji events.
4. W katalogu **azure-backend** wykonaj poniższe polecenia w Pythonie 3.12 z Tkinter. Przy pobieraniu zastąp APP nazwą aplikacji, GATEWAY_UUID nazwą folderu bramy, a EVENT_ID identyfikatorem z listy zdarzeń. Skrypt zapyta o klucz odczytu.

</details>

**Local JSON viewer / Podgląd lokalnych plików JSON**

```sh
python -m pip install Pillow
python view_events.py
```

**List and download events / Lista i pobieranie zdarzeń**

```sh
python download_event.py https://APP.azurewebsites.net/api/events GATEWAY_UUID
python download_event.py https://APP.azurewebsites.net/api/events GATEWAY_UUID --id EVENT_ID
```

## License

This project's original code is licensed under the terms of the [MIT License](LICENSE).

Third-party components retain their own licenses: [Nordic Semiconductor](peripheral_lbs/LICENSE-Nordic), [STMicroelectronics](peripheral_lbs/third_party/vl53l5cx/LICENSE.md) and [Arducam](peripheral_lbs/third_party/arducam/LICENSE). Nordic 5-Clause code is for use with Nordic integrated circuits only.
