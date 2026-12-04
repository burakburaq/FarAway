# Installation
FarAway is an experimental client mod for Minecraft Java Edition 26.3.

## Requirements
- Java 25 and Minecraft 26.3 with the OpenGL graphics API
- Fabric Loader 0.20.1 or newer and Fabric API, or NeoForge 26.3.0.119 or newer on the 26.3 line
- Gradle 9.6.0 when building from source

Sodium is optional. The tested configurations use Sodium 0.9.2 on Fabric
and Sodium 0.9.3 on NeoForge.

## Build and run
Set `JAVA_HOME` to JDK 25, make Gradle available on your `PATH`, and run from the project root:
```sh
gradle build
gradle -PfarawayWorldGrid runClient
```

Build output is in `build/libs/`. Place the same FarAway JAR in the `mods/`
folder of a Minecraft 26.3 Fabric or NeoForge profile.

On Windows, `start-client.cmd` also works if JDK 25 is installed under `.tools/java/` and Gradle 9.6.0 under `.tools/gradle-9.6.0/`. These local tools are not included in the repository.

Open the mod settings in-game with `/faraway settings`. See `LICENSE` for usage terms.

## Isolated compatibility profiles on Windows

Use PowerShell 7 to prepare the 26.3 pilot and a project-local Prism Launcher:

```powershell
.\scripts\setup-test-profiles.ps1 -MinecraftVersion 26.3 -InstallLauncher
& .\.tools\prism-12.0.0\prismlauncher.exe --dir (Join-Path (Get-Location) 'run/.launcher')
```

Run `./scripts/setup-test-profiles.ps1` without a version to prepare the entire matrix in
`scripts/test-profiles.json`. Prism uses the shared assets, libraries, and Java runtimes
under its application root. Each instance points to its own game directory at
`run/<minecraft>/<loader>/<vanilla|sodium>/`. Sign in once in that launcher root.
Prism downloads Minecraft and the loaders as needed when a profile starts.
Prism groups profiles by Minecraft release family and variant, for example
26.3.x Sodium and 26.3.x Vanilla. Double-click start-test-launcher.cmd after setup.
The setup script installs the pinned Fabric API and Sodium files with checksum
verification. Here, `vanilla` denotes a profile without Sodium.

To copy a test world and deploy one packaged FarAway release to every profile
for a Minecraft version:

```powershell
.\scripts\setup-test-profiles.ps1 -MinecraftVersion 26.3 `
    -WorldTemplate 'run/saves/FarAway-M2-Seed0' `
    -FarAwayJar 'build/libs/FarAway-0.1.0-alpha.1+mc26.3.jar'
```

Supply a world saved in the matching Minecraft version. Each profile receives
its own copy without the FarAway disk cache or session lock. Existing profile
worlds and configuration are preserved. The script verifies that every managed
`FarAway.jar` matches the supplied artifact. The four 26.3 profiles can use
the same JAR. Profiles for other Minecraft versions await their own ports.
