# 📊 Binary Options Trading Signals App

> **M5 technical-signal demo for Android**  
> Uses technical indicators and an offline simulator. It is not connected to Bullx and does not receive Bullx prices.

Built with **Jetpack Compose**, **Hilt**, **Kotlin Coroutines & Flows**, and a **custom OTC market simulator** for reliable testing and demos.

---

## 🎬 App Demo

<p align="center">
  <img src="demo/app_demo.gif" width="320" alt="App Demo" />
</p>

---

## ✨ Key Features

### 📈 Signal Engine
- Monitoring of multiple example currency pairs in five-minute (M5) intervals
- Technical indicator analysis:
  - EMA 9 / EMA 20 crossovers
  - RSI (14)
  - ADX (14)
  - EMA slope confirmation
- **Confidence-based signals** (0–100%)

### 🎨 UI & UX
- Clean **Material 3** design
- Signal cards with planned M5 entry time, live countdown, and a ten-second heads-up
- Bottom-sheet **signal history**
- Pair selection & live monitoring dashboard

### 🧪 Simulator Mode (Offline)
- Fully **offline-capable**
- No API keys required
- Synthetic demonstration candles aligned to five-minute boundaries
- Ideal for development, testing, and demos

---

## ⏱️ M5 mode and Bullx connection status

- Simulator candles, monitoring cadence, and optional Alpha Vantage test interval are configured for **5 minutes (M5)**.
- Signals display the next planned M5 entry time and a live countdown; the final ten seconds are highlighted.
- The default data source remains a **synthetic simulator**. The app is **not connected to Bullx**, and its signals must not be treated as Bullx market signals.
- The optional Alpha Vantage feed is ordinary forex test data, not Bullx OTC pricing. No official, documented Bullx market-data API was verified for this project.

## 🎯 Why This Project Exists

OTC binary options markets—especially during weekends—use **broker-specific synthetic price feeds** that are **not publicly available** through free APIs.

Most public forex APIs only provide **weekday market data**, making them unsuitable for OTC signal development.

This project was built to:
- Demonstrate a realistic **indicator-based trading signal system**
- Provide a **fully functional offline demo** using a custom market simulator
- Serve as a modern **Jetpack Compose + Hilt reference project**
- Allow easy future integration with real broker APIs

---

## 🛠️ Tech Stack

| Category | Technology | Purpose |
|--------|------------|---------|
| UI | Jetpack Compose | Modern declarative UI |
| Architecture | MVVM + Hilt | Clean architecture & DI |
| Asynchronous | Kotlin Coroutines & Flows | Reactive real-time data |
| Data Layer | Repository Pattern | Separation of concerns |
| Indicators | Custom EMA / RSI / ADX | Lightweight, no TA libs |
| Market Data | **MarketDataSimulator** | OTC-style candle generation |
| Real API (Optional) | Alpha Vantage | Weekday forex data |
| Logging | android.util.Log | Simple debugging |

---

## 🔌 Alpha Vantage & Simulator Strategy

### Alpha Vantage (Optional)
- Base URL:  https://www.alphavantage.co/
- Clean, well-documented REST API
- Useful for **weekday forex testing**

## ⚠️ Disclaimer
This application is for **educational and demonstration purposes only**.  
It does **not** provide financial advice or guarantee trading outcomes.

---

## ⭐ If you like this project
Give it a ⭐

## 🐍 Python strategy scripts

The Android APK now embeds Python 3.11 through Chaquopy. The strategy editor accepts Python code only. Each strategy may define `analyze(candles)`, `DEMEX.analyze(candles)`, or one named function such as `DEMEX_GO_2024(candles)`, returning a dictionary containing `signal` with `CALL`, `PUT`, or `NONE`. Each candle is a dictionary with `open`, `high`, `low`, `close`, `timestamp`, and `volume`.

The APK remains responsible for M5 monitoring, native pre-signal detection, historical backtesting, asset ranking, and Telegram delivery. See [the Python strategy contract](docs/PYTHON_PANEL_CONTRACT.md) for the complete interface.
