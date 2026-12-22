# MC Data Bridge - Release Notes (v2.2.4)

## Overview

Version 2.2.4 adds Minecraft 26.4 ("Deep Freeze") compatibility, modernizes map metadata preservation for Paper and 1.21.5+ data components, and upgrades core dependencies for seamless cross-server player data and item synchronization on Minecraft 1.21.x – 26.4.x servers.

---

## Key Changes

### 📦 Minecraft 26.4 Compatibility
- **Dependency Upgrades:** Upgraded `io.papermc.paper:paper-api` to `26.4.1.build.81-alpha`, `de.tr7zw:item-nbt-api` to `2.16.2`, `com.mysql:mysql-connector-j` to `26.10.0`, `com.google.code.gson:gson` to `2.15.0`, `org.ow2.asm` to `9.11.1`, and test dependencies (`mockmc-v26.4:0.1.5`, `mockito:5.25.0`).
- **Full 26.4 Data & Component Support:** Verified compatibility with Minecraft 26.4 ("Deep Freeze") items, data components, and status effects (including round-trip serialization for the new `minecraft:freezing` effect).

### 🐛 Bug Fixes
- **Failed Server Switch Unfreeze & Lock Rollback (Velocity + Backend):** Fixed an issue where a failed server transfer (e.g., target server outdated, full, whitelisted, or unreachable) left the player's hotbar and inventory frozen on the origin server without a DB lock. Velocity now listens to `KickedFromServerEvent` (and skips cancelled/same-server `ServerPreConnectEvent`s) to send a `CancelSwitch` rollback signal back to the origin server, which waits for any in-flight save, re-acquires the DB lock and heartbeat, and immediately unfreezes the player (with a 10-second safety timeout fallback and safe kick if lock re-acquisition fails).

### ✨ Modern API Improvements & Code Quality
- **Adventure & 1.21.5+ Map Metadata Preservation:** Updated cross-server map synchronization to copy display names and lore via Paper's Adventure `Component` API (preserving RGB, gradients, and rich formatting) and `CustomModelDataComponent` (`1.21.5+`), with automatic `LinkageError`-safe fallbacks for Spigot/Bukkit and `1.21.0–1.21.3`.
- **Modern NBT-API File Handling:** Migrated map `.dat` persistence from deprecated `NBTFile` to `NBT.getFileHandle()`.
- **Cleanup & Test Modernization:** Tightened null-safety in lock-release messaging and gamemode restoration, removed dead config helper code, and updated test suites away from deprecated/for-removal Paper APIs.

---

_For installation instructions and configuration details, please refer to [README.md](README.md), [ARCHITECTURE.md](ARCHITECTURE.md), and [DATABASE_SETUP.md](DATABASE_SETUP.md)._
