[![README](https://img.shields.io/badge/VIEW-README-blue?style=for-the-badge)](README.md) 

# FarAway Roadmap

This document outlines the planned goals for each FarAway release. Goals may change during development; their inclusion does not mean they are complete.

## Planned Mod Loader Support

For supported Minecraft versions:

- Fabric: Minecraft 1.16.5 and newer
- NeoForge: Minecraft 1.21.x and newer
- Forge: Minecraft 1.20.x and older

## Status

- [x] Completed
- [ ] Planned
- [ ] **In progress**

## 0.1.0 - Client Stability and Performance

- [ ] Improve stability and run performance tests on Minecraft 26.3 with Fabric and NeoForge, both with and without Sodium

### 0.1.1 - Seed-Based Multiplayer

- [ ] Generate multiplayer LODs on the client using a manually entered world seed, without requiring a server-side component
- World generation settings, datapacks, and mods must also be compatible for generated terrain to match the server

### 0.1.2 - Singleplayer Distant Changes

- [ ] Reflect distant block changes in singleplayer LODs and validate tile refresh for later multiplayer support

## 0.2.0 - Server-Side Support

- [ ] Send LOD tiles from Fabric and NeoForge servers and synchronize distant changes with clients

### 0.2.1 - Paper and Purpur Plugin

- [ ] Add a Paper plugin for server-provided LOD tiles and distant changes, and verify it on Purpur

### 0.2.2 - Folia Compatibility

- [ ] Add Folia support and verify region-owned world access and scheduling

## 0.3.0 - Initial Iris Shader Compatibility

- [ ] Initial shader support through Iris

## 0.4.0 - Minecraft 26.x Support

- [ ] Expand Minecraft 26.x support to 26.1, 26.1.1, 26.1.2, and 26.2

## 0.5.0 - Minecraft 1.21.x Support

- [ ] Backport to Minecraft 1.21.11, 1.21.10, 1.21.8, 1.21.5, 1.21.4, and 1.21.1

## 0.6.0+ - Legacy Minecraft Support

These backports are planned but not guaranteed.

- [ ] **0.6.0:** Minecraft 1.20.4 and 1.20.1
- [ ] **0.7.0:** Minecraft 1.19.4, 1.19.2, and 1.18.2
- [ ] **0.8.0:** Minecraft 1.17.1 and 1.16.5
- [ ] **0.9.0:** Minecraft 1.12.2 and 1.7.10
- [ ] Add and verify Forge client-side support, server-side LOD transfer, and distant changes for these targets
