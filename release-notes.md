# MC Data Bridge - Release Notes (v2.2.4)

## Overview

Version 2.2.4 adds Minecraft 26.4 ("Deep Freeze") compatibility, updating core dependencies and Paper API target versions for seamless cross-server player data and item synchronization on Minecraft 26.4+ servers.

---

## Key Changes

### 📦 Minecraft 26.4 Compatibility
- **Dependency Upgrades:** Upgraded `io.papermc.paper:paper-api` to `26.4.1.build.81-alpha`, `de.tr7zw:item-nbt-api` to `2.16.2`, `com.mysql:mysql-connector-j` to `26.10.0`, `com.google.code.gson:gson` to `2.15.0`, `org.ow2.asm` to `9.11.1`, and test dependencies (`mockmc-v26.4:0.1.5`, `mockito:5.25.0`).
- **Full 26.4 Data & Component Support:** Verified compatibility with Minecraft 26.4 ("Deep Freeze") items, data components, and status effects (including the new `minecraft:freezing` effect).

---

_For installation instructions and configuration details, please refer to [README.md](README.md), [ARCHITECTURE.md](ARCHITECTURE.md), and [DATABASE_SETUP.md](DATABASE_SETUP.md)._
