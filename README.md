<div align="center">

# Dubnium

### Native DirectX 12 GPU-Driven Rendering Backend for Minecraft 26.2

*A performance-focused derivative of [DirectXmod](https://github.com/366862732/DirectXmod) — engineered for ultra-low draw-call overhead, locked 1% / 0.1% lows, and busy multiplayer servers.*

<p>
  <a href="https://github.com/bro4cvf-hash/Dubnium"><img src="https://img.shields.io/badge/Minecraft-26.2-62B47A?style=for-the-badge&logo=minecraft&logoColor=white" alt="Minecraft 26.2"></a>
  <a href="https://adoptium.net/"><img src="https://img.shields.io/badge/Java-25-ED8B00?style=for-the-badge&logo=openjdk&logoColor=white" alt="Java 25"></a>
  <a href="https://fabricmc.net/"><img src="https://img.shields.io/badge/Fabric-0.19.3+-DBD0B4?style=for-the-badge&logo=fabric&logoColor=black" alt="Fabric Loader"></a>
  <a href="https://learn.microsoft.com/en-us/windows/win32/direct3d12/direct3d-12-graphics"><img src="https://img.shields.io/badge/Backend-Direct3D%2012-0078D4?style=for-the-badge&logo=windows&logoColor=white" alt="Direct3D 12"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache%202.0-blue?style=for-the-badge" alt="Apache 2.0 License"></a>
</p>

<p>
  <a href="#credits--attribution">Credits</a> •
  <a href="#architecture">Architecture</a> •
  <a href="#benchmarks">Benchmarks</a> •
  <a href="#whats-new-in-dubnium">Features</a> •
  <a href="#getting-started">Build &amp; Install</a> •
  <a href="#configuration--flags">Config &amp; Flags</a>
</p>

</div>

---

> [!IMPORTANT]
> ## Credits & Attribution
>
> **Dubnium** is built directly on top of [**DirectXmod**](https://github.com/366862732/DirectXmod) by its original authors. All core Direct3D 12 / Direct3D 11 backend architecture, NVIDIA NGX DLSS & Intel XeSS integration, voxel LOD engine, DXR ray-traced shadows, shader pack pipeline, and settings UI come from the upstream project:
>
> | Role | Author | Upstream Module |
> | :--- | :--- | :--- |
> | **Original Creator (DirectX12)** | **xiaozi Graphics Development Team** / **Sleepy Shirakawa Azusa** (`爱睡觉的白洲梓`) | `DirectXmod` (`fabric/`, `native/`) |
> | **Original Contributor (DirectX11)** | **Lelouch** / **izaart95-jpg** | `DirectX11mod` |
> | **Upstream Repository** | [**github.com/366862732/DirectXmod**](https://github.com/366862732/DirectXmod) | Base commit `43ae3a6` |
>
> Licensed under the **Apache License, Version 2.0** — see [LICENSE](LICENSE), [NOTICE](NOTICE), and [ASSET-LICENSE](ASSET-LICENSE).

---

## What's New in Dubnium

Built on top of upstream **DirectXmod** (`gl4dx12` / Minecraft 26.2 / Java 25), Dubnium adds **39 native C++ `.cpp` modules**, **82 client Mixins**, and **16 JUnit 5 test suites**:

| Area | Key Improvements |
| :--- | :--- |
| **GPU-Driven Terrain** | Native D3D12 mesh rendering (`dx12_gpu_terrain_mesh.cpp`, `gpu_terrain_mesh.hlsl`), **NPOT-safe Hi-Z occlusion culling**, single-dispatch LDS bitonic sort (`<= 2048` translucent keys) with multi-pass global bitonic sort fallback up to `16,384` keys |
| **GPU-Driven World Passes** | Dedicated GPU pipelines for **entities / chests** (with pixel-accurate 2×3 affine enchantment glint UV matrices), **particles** (`48B` instances, `snorm16` quat VS expansion), **dropped/rendered items**, **animated atlas textures**, **UI & world text quads** (bindless `Texture2D[256]` + PS scissor), and **weather** |
| **Frame Graph, PSO & Memory** | Lightweight frame graph (`dx12_frame_graph`), persistent PSO/shader cache (`dx12_pso_cache`), heap pool (`dx12_heap_pool`), sticky-pass batching (`Dx12StickyPass`), coalesced `ResourceBarrier` batches, and expanded upload/overflow ring pools |
| **1% / 0.1% Low Stabilization** | `timeBeginPeriod(1)` timer resolution, tuned fence/async/present spin budgets (`200 us` / `150 us`), inline worker-0 bundle execution, render-thread `tryLock()` occlusion checks, and camera-closest coalesced terrain upload budgets |
| **Multiplayer Tuning** | Resident-section vanilla re-upload skipping, 512-slot local-space nametag glyph cache, `VarHandle`-backed GUI item atlas stamping, per-frame config caching, and expanded UI/entity pools for crowded spawns, mega-farms, and 54-slot chest GUIs |
| **Culling & CPU Micro-Opts** | Block-face, leaves, mangrove roots, entity, block-entity, particle, and sign-text culling; selective NBT reading for LOD caches; ASCII fast-path text measurement & string-width caching |
| **Core DirectXmod Features** | Native D3D12 bypass of OpenGL, **NVIDIA DLSS / Frame-Gen**, **Intel XeSS**, **DXR ray-traced shadows**, **voxel LOD far-distance (32–1024 chunks)**, **FXAA / CAS upscaling**, **custom shader packs**, and **F10 ITRP offline rendering** |

---

## Architecture

```mermaid
flowchart LR
    subgraph MC["Minecraft 26.2 (Java 25 / Fabric)"]
        Game["Game / Level / GUI"]
        Mixins["82 Client Mixins\n(culling, fast text, hooks)"]
        Managers["GPU Managers\nTerrain • Entity • Particle\nItem • AnimTex • UI • Weather"]
        LOD["Voxel LOD & Culling\nBlockFace • Occlusion • Selective NBT"]
        Game --> Mixins --> Managers
        Mixins --> LOD
    end

    subgraph Async["Scheduling & State"]
        FG["Dx12FrameGraph\n(pass prologue & barriers)"]
        Pool["Dx12AsyncContext\n(up to 8 bundle workers)"]
        Sticky["Dx12StickyPass\n(batched uploads)"]
        Managers --> FG
        Managers --> Sticky
        Managers --> Pool
    end

    subgraph Native["Native D3D12 Engine (dx12_mc.dll)"]
        JNI["JNI Bridge\n(jni_bridge*.cpp)"]
        PSO["PSO & Shader Cache\n+ Heap Pool"]
        GPUTerrain["GPU Terrain Mesh\nHi-Z Cull + Bitonic Sort"]
        GPUPasses["GPU Entity / Particle /\nItem / AnimTex / UI / Weather"]
        RT["DXR Shadows\nDLSS / DLSS-FG / XeSS"]
        FG --> JNI
        Sticky --> JNI
        Pool --> JNI
        JNI --> PSO
        JNI --> GPUTerrain
        JNI --> GPUPasses
        JNI --> RT
    end

    GPUTerrain --> GPU["Direct3D 12 GPU\nSwapchain Present"]
    GPUPasses --> GPU
    RT --> GPU
```

---

## Benchmarks

> [!NOTE]
> All numbers below are **synthetic GPU microbenchmarks** measured with `bench/dx12_bench.exe` on an **NVIDIA GeForce RTX 5060** (`1280×720`, `warmup=60`, `timed=400`). They measure individual native D3D12 engine speedups against the corresponding non-GPU-driven baseline inside the benchmark harness. Real in-world FPS depends on your CPU, world complexity, render distance, and mods.

### Speedup vs Baseline (RTX 5060 — Higher is Better)

```mermaid
xychart-beta
    title "GPU-Driven Pipeline Speedup (x vs Baseline, RTX 5060)"
    x-axis ["Entities 200", "Entities 100", "Entities 50", "Chests 500", "Particles 10k", "Particles 2k", "Water 1.2k", "HUD 2k", "HUD 500"]
    y-axis "Speedup (x)" 0 --> 32
    bar [28.26, 22.25, 13.73, 12.68, 10.77, 7.24, 6.37, 3.50, 2.24]
```

### Combined Full-Frame Stage Breakdown (RTX 5060 — Lower is Better)

Measured across the combined `full_frame_all_waves+present` run (**338.8 µs total / 2,951 FPS** with all 7 GPU engines active):

```mermaid
xychart-beta
    title "Combined Frame Time Breakdown (µs, RTX 5060, 1280x720)"
    x-axis ["Terrain", "AnimTex", "Weather", "Particles", "UI/Text", "Water", "Items", "Chests", "Acquire+Blit", "Submit", "Present"]
    y-axis "Time (µs)" 0 --> 120
    bar [28.0, 24.2, 22.9, 17.0, 12.4, 4.8, 4.2, 3.7, 63.5, 47.6, 104.6]
```

<details>
<summary><b>View full benchmark table (including crossover notes)</b></summary>

#### Latest Verified GPU Engine Numbers (RTX 5060, `1280×720`)

| Benchmark Workload | GPU Time (µs) | Speedup vs Baseline | Notes |
| :--- | ---: | ---: | :--- |
| `E_gpu_200` (200 entities) | `96.1 µs` | **28.26×** | Waves 1–3 suite |
| `E_gpu_100` (100 entities) | `65.3 µs` | **22.25×** | Waves 1–3 suite |
| `E_gpu_50` (50 entities) | `55.3 µs` | **13.73×** | Waves 1–3 suite |
| `W1_gpu_chests_500` (500 chests) | `66.0 µs` | **12.68×** | Waves 1–3 suite |
| `W3_gpu_particles_10k` (10k particles) | `275.9 µs` | **10.77×** | Waves 1–3 suite |
| `W3_gpu_particles_2k` (2k particles) | `87.0 µs` | **7.24×** | Waves 1–3 suite |
| `W2_gpu_water_1200` (1,200 water sections) | `72.8 µs` | **6.37×** | Waves 1–3 suite |
| `W6_gpu_hud_2000` (2,000 HUD quads) | `54.9 µs` | **4.04×** | Post-stabilization (`71.7 µs` / `3.50×` in W1–3) |
| `W4_gpu_items_500` (500 items) | `61.9 µs` | **2.68×** | Post-stabilization |
| `W6_gpu_hud_500` (500 HUD quads) | `53.5 µs` | **2.24×** | Waves 1–3 suite |
| `W5_gpu_animtex_256` (256 sprites × 5 mips) | `48.5 µs` | **1.86×** | Post-stabilization |
| `W6_gpu_glyphs_2000` (2,000 glyphs) | `49.7 µs` | **1.36×** | Post-stabilization |

> [!TIP]
> **Known crossover points**: Animated atlas compute updates (`dx12_gpu_anim_tex`) have a barrier/heap overhead below ~96 dirty sprites (`64` sprites measured `38.6 µs` vs `27.9 µs` CPU baseline), so `TextureAtlasAnimGpuMixin` gates GPU dispatch behind `-Ddx12.gpuAnimTexMinDirty=96`.

</details>

---

## Requirements

| Component | Requirement |
| :--- | :--- |
| **OS** | Windows 10 / 11 (x64) |
| **Java** | JDK 25 (64-bit) |
| **Minecraft** | `26.2` (Mojang official mappings) |
| **Fabric Loader** | `>= 0.19.3` |
| **Fabric API** | `0.156.0+26.2` |
| **GPU** | Direct3D 12–capable GPU (NVIDIA/Intel required for DLSS/XeSS) |
| **Build Tools** *(optional)* | Visual Studio 2022 Build Tools + CMake 3.20+ + Ninja (for rebuilding `dx12_mc.dll`) |

---

## Getting Started

### Installation

Drop the built JAR into your Fabric `mods/` folder alongside Fabric API (and optionally ModMenu):

```text
mods/
├── gl4dx12-0.1.0.jar          # Dubnium (mod id: gl4dx12)
├── fabric-api-0.156.0+26.2.jar
└── modmenu-*.jar              # Optional settings UI
```

The precompiled native library (`dx12_mc.dll`) is bundled inside the JAR and extracted automatically to `<game_dir>/dx12mod/dx12_mc.dll` on startup.

### Building from Source

#### 1. Rebuild Native DLL (`dx12_mc.dll`) *(optional)*

```powershell
cmd /c 'call "C:\Program Files (x86)\Microsoft Visual Studio\2022\BuildTools\VC\Auxiliary\Build\vcvars64.bat" && cmake --build "native\build" --parallel && copy /y "native\build\bin\dx12_mc.dll" "fabric\src\main\resources\dx12_mc.dll"'
```

If configuring CMake from scratch, pass `-DJAVA_HOME="<path-to-jdk-25>"` and `-G Ninja -DCMAKE_BUILD_TYPE=Release`.

> [!WARNING]
> Always copy the rebuilt `native\build\bin\dx12_mc.dll` into `fabric\src\main\resources\dx12_mc.dll` before building the Fabric JAR — otherwise the runtime will continue loading the old bundled DLL.

#### 2. Build the Fabric JAR

```powershell
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-25.0.4.101-hotspot"
Set-Location fabric
.\gradlew.bat build --no-daemon
```

Output: `fabric/build/libs/gl4dx12-0.1.0.jar`

#### 3. Run Unit Tests

```powershell
Set-Location fabric
.\gradlew.bat test --no-daemon
```

---

## Configuration & Flags

Settings are stored in `{game_dir}/config/DirectXmod.properties` and editable through the in-game Video Settings / ModMenu UI.

| Option | Description | Default |
| :--- | :--- | :---: |
| `aa_mode` | Anti-aliasing mode (`0` = Off, `1` = FXAA) | `1` |
| `render_scale` | Internal render resolution (`50`–`100%`) | `100` |
| `upscale_mode` | Upscale filter (`0` = Bilinear, `1` = CAS sharpen) | `0` |
| `upscale_sharpness` | CAS sharpen strength (`0`–`100`) | `60` |
| `dlss_sr` / `dlss_quality` | NVIDIA DLSS Super Resolution & preset | `0` |
| `frame_gen` | NVIDIA DLSS Frame Generation (`0`/`1`) | `0` |
| `xess_sr` | Intel XeSS Super Resolution (`0`/`1`) | `0` |
| `lod_enabled` / `lod_distance` | Voxel LOD far-distance rendering (`32`–`1024` chunks) | `0` |
| `lod_debug` | Mip heatmap probe (magenta = missing sprite rect) | `0` |

<details>
<summary><b>Environment variables & JVM tuning flags</b></summary>

#### Environment Variables (Native & Diagnostics)

| Variable | Effect |
| :--- | :--- |
| `DX12_PROF=1` | Enable lightweight frame-time profiling (`Dx12RenderProf`) |
| `DX12_LOG_VERBOSE=1` | Enable verbose per-frame diagnostic logs (also implies `DX12_PROF=1`) |
| `DX12_ASYNC=0` | Disable parallel P33 bundle recording worker pool |
| `DX12_ASYNC_WORKERS=1..8` | Override async bundle recording worker thread count (default `8`) |
| `DX12_BUNDLE_MODE=serial` | Force serial bundle recording |
| `DX12_MAX_PRESENT_INFLIGHT=N` | Cap in-flight swapchain presents (default `0` for safe rotation) |
| `DX12_DEBUG_LAYER=1` | Enable the Direct3D 12 debug layer |
| `DX12_NATIVE_LOG_FILE=<path>` | Redirect native C++ logs to a file |
| `DX12_DIAG_GREEN=1` / `WHITE=1` / `GRAY=<0..1>` / `WHITE_LIGHT=1` | Diagnostic shader probes |

#### JVM System Properties (`-D`)

| Property | Effect |
| :--- | :--- |
| `-Ddx12.gpuWater` | Toggle GPU-driven translucent water rendering & bitonic sort |
| `-Ddx12.gpuParticles` | Toggle GPU-driven particle expansion |
| `-Ddx12.gpuItems` | Toggle GPU-driven item rendering |
| `-Ddx12.gpuAnimTex` | Toggle GPU-driven atlas texture animation |
| `-Ddx12.gpuAnimTexMinDirty=96` | Minimum dirty animated sprites before using GPU compute |
| `-Ddx12.gpuWorldText` | Toggle GPU-driven world/nametag text |
| `-Ddx12.gpuHud` | Toggle GPU-driven HUD quad batching |
| `-Ddx12.gpuWeather` | Toggle GPU-driven rain/snow rendering |
| `-Ddx12.gpuTerrainSkipVanillaReupload=true` | Skip vanilla re-uploads for GPU-resident terrain sections |
| `-Ddx12.gpuTerrainMaxUploadsPerFrame=6` | Per-frame terrain upload cap for frame-pacing stability |
| `-Ddx12.gpuTerrainUploadBudgetMs=0.65` | Per-frame terrain upload time budget (ms) |

#### Hotkeys

| Key | Action |
| :--- | :--- |
| **`F10`** | Toggle ITRP offline rendering mode (frozen time + sub-pixel jitter + temporal accumulation) |

</details>

<details>
<summary><b>Project layout</b></summary>

```text
Dubnium/
├── fabric/
│   ├── src/main/java/com/xgdt/dx12/
│   │   ├── Dx12Mod.java          # Fabric client entrypoint
│   │   ├── config/               # Dx12Config
│   │   ├── cull/                 # BlockFaceCuller, OcclusionCuller, UberAllocCache
│   │   ├── d3d12/                # Low-level JNA/adapter wrappers
│   │   ├── dx12/                 # Core D3D12 backend, FrameGraph, StickyPass, AsyncContext
│   │   ├── entity/               # GPU entity & static block-entity caches
│   │   ├── gui/                  # Glass UI, video settings, GPU UI/text, FPS overlay
│   │   ├── item/                 # GPU item manager & geometry cache
│   │   ├── lod/                  # Voxel LOD cache, selective NBT reader, mesher
│   │   ├── mixin/                # 82 MC 26.2 client Mixins (gl4dx12.mixins.json)
│   │   ├── particle/             # GPU particle manager & extract guard
│   │   ├── shaderpack/           # Custom shader pack support
│   │   ├── terrain/              # GPU terrain manager, material classifier, vertex packer
│   │   ├── texture/              # GPU animated texture config
│   │   └── weather/              # GPU weather config
│   ├── src/main/resources/
│   │   ├── dx12_mc.dll           # Bundled native D3D12 DLL
│   │   ├── fabric.mod.json
│   │   └── gl4dx12.mixins.json
│   └── src/test/                 # 16 JUnit 5 test suites
├── native/
│   ├── CMakeLists.txt
│   └── src/
│       ├── dx12_device.cpp/h     # Core D3D12 device, ring allocator, barriers
│       ├── dx12_surface.cpp      # Swapchain & present pacing
│       ├── dx12_frame_graph.*    # Frame graph orchestration
│       ├── dx12_heap_pool.*      # Reusable GPU heap pool
│       ├── dx12_pso_cache.*      # Shader & PSO caching
│       ├── dx12_async_*          # P33 parallel bundle recording
│       ├── dx12_gpu_terrain*     # GPU terrain mesh + Hi-Z + bitonic sort
│       ├── dx12_gpu_entities.*   # GPU entities & chests + glint
│       ├── dx12_gpu_particles.*  # GPU particles
│       ├── dx12_gpu_items.*      # GPU items
│       ├── dx12_gpu_anim_tex.*   # GPU animated atlas textures
│       ├── dx12_gpu_ui_text.*    # GPU glyphs & HUD quads
│       ├── dx12_gpu_weather.*    # GPU rain/snow
│       ├── dx12_rt_scene.*       # DXR ray-traced shadows
│       ├── ngx_dlss*             # NVIDIA DLSS / Frame-Gen
│       ├── xess_render.*         # Intel XeSS
│       ├── jni_bridge*.cpp       # JNI bindings
│       └── shaders/              # HLSL shaders (gpu_terrain_mesh.hlsl)
├── DLSS/                         # NVIDIA NGX SDK headers & release DLLs
├── shaderpacks/                  # Shader pack format docs & assets
└── voxy/                         # Voxy LOD reference implementation
```

</details>

---

## License

- **Code**: [Apache License 2.0](LICENSE)
- **Assets**: [CC0 1.0 Universal](ASSET-LICENSE)
- **Attribution**: See [NOTICE](NOTICE) for copyright and upstream attribution to **DirectXmod** (`366862732/DirectXmod`).
- **Third-Party SDKs**: NVIDIA NGX / DLSS (`DLSS/`) and Intel XeSS headers (`native/third_party/xess/`) remain subject to their respective vendor license terms.
