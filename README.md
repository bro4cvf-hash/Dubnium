<div align="center">

<h1>Dubnium</h1>

<p><strong>Native DirectX 12 GPU-Driven Rendering Backend for Minecraft 26.3</strong></p>

<p>
  <em>A performance-focused derivative of <a href="https://github.com/366862732/DirectXmod">DirectXmod</a> — engineered for ultra-low draw-call overhead, rock-solid 1% / 0.1% lows, and crowded multiplayer servers.</em>
</p>

<p>
  <a href="https://github.com/bro4cvf-hash/Dubnium"><img src="https://img.shields.io/badge/Minecraft-26.3-62B47A?style=for-the-badge&logo=minecraft&logoColor=white" alt="Minecraft 26.3"></a>
  <a href="https://adoptium.net/"><img src="https://img.shields.io/badge/Java-25-ED8B00?style=for-the-badge&logo=openjdk&logoColor=white" alt="Java 25"></a>
  <a href="https://fabricmc.net/"><img src="https://img.shields.io/badge/Fabric-0.20.1+-DBD0B4?style=for-the-badge" alt="Fabric Loader 0.20.1+"></a>
  <a href="https://learn.microsoft.com/en-us/windows/win32/direct3d12/direct3d-12-graphics"><img src="https://img.shields.io/badge/Direct3D-12%20%7C%20SM%206.5-0078D4?style=for-the-badge&logo=windows&logoColor=white" alt="Direct3D 12 Shader Model 6.5"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache%202.0-2F80ED?style=for-the-badge" alt="Apache 2.0 License"></a>
</p>

<p>
  <img src="https://img.shields.io/badge/C%2B%2B17-159%20.cpp%20%7C%2081%20.h%20%7C%203%20.hlsl-00599C?style=flat-square&logo=cplusplus&logoColor=white" alt="Native C++17">
  <img src="https://img.shields.io/badge/Java-515%20main%20%7C%20202%20mixins-5382A1?style=flat-square" alt="Java codebase">
  <img src="https://img.shields.io/badge/JUnit%205-82%20test%20files-25A162?style=flat-square" alt="JUnit 5 tests">
  <img src="https://img.shields.io/badge/Platform-Windows%2010%2F11%20x64-0078D6?style=flat-square" alt="Windows x64">
  <img src="https://img.shields.io/badge/RTX%205060-3%2C234%20FPS%20combined%20bench-76B900?style=flat-square&logo=nvidia&logoColor=white" alt="RTX 5060 benchmark">
</p>

<p>
  <a href="#highlights">Highlights</a> ·
  <a href="#credits--attribution">Credits</a> ·
  <a href="#whats-new-in-dubnium">Features</a> ·
  <a href="#architecture">Architecture</a> ·
  <a href="#benchmarks">Benchmarks</a> ·
  <a href="#video-settings-ui">UI</a> ·
  <a href="#getting-started">Install &amp; Build</a> ·
  <a href="#configuration--flags">Config</a> ·
  <a href="#project-layout">Layout</a>
</p>

</div>

---

## Highlights

<table>
  <tr>
    <td width="33%" valign="top">
      <strong>Unified D3D12 Scene Core</strong><br>
      Single v1.1 <code>DESCRIPTORS_VOLATILE</code> universal root signature, shared 16,384-slot bindless heap, and one fail-closed <code>whiteTex</code> shared across all 8 native GPU sub-engines.
    </td>
    <td width="33%" valign="top">
      <strong>8 GPU-Driven Sub-Engines</strong><br>
      Terrain (SM 6.5 AS+MS + Hi-Z), entities &amp; block entities, items, particles, animated atlas textures, UI/world text, and weather — all running natively in <code>dx12_mc.dll</code>.
    </td>
    <td width="33%" valign="top">
      <strong>1% &amp; 0.1% Low Focus</strong><br>
      Off-Core-0 thread placement, EcoQoS disabled, MMCSS <code>"Games"</code> priority, Reflex-style pacing, buffer pool retention, and work-conserving tick slicers.
    </td>
  </tr>
  <tr>
    <td width="33%" valign="top">
      <strong>SM 6.5 Terrain &amp; LOD</strong><br>
      Mesh-shader terrain with NPOT-safe Hi-Z occlusion culling, bitonic translucent sorting, 1-pass <code>DirectTerrainMesher</code>, and voxel LOD up to 1,024 chunks.
    </td>
    <td width="33%" valign="top">
      <strong>Upscaling &amp; Ray Tracing</strong><br>
      Inherits NVIDIA DLSS SR / Frame-Gen, Intel XeSS SR, FXAA / CAS sharpening, DXR ray-traced shadows, custom HLSL shader packs, and F10 offline rendering.
    </td>
    <td width="33%" valign="top">
      <strong>Clean &amp; Tested</strong><br>
      Every hand-written logic file kept under 350 lines across 19 Java packages and 19 native dirs, backed by 82 JUnit 5 test suites and strict ABI / JNI parity checks.
    </td>
  </tr>
</table>

---

> [!IMPORTANT]
> ## Credits & Attribution
>
> **Dubnium** is built directly on top of [**DirectXmod**](https://github.com/366862732/DirectXmod) by its original authors. All core Direct3D 12 / Direct3D 11 backend architecture, NVIDIA NGX DLSS & Intel XeSS integration, voxel LOD engine, DXR ray-traced shadows, shader pack pipeline, and base UI originate from the upstream project:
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

Built on **Minecraft 26.3** (Mojang official mappings), **Java 25**, and **Fabric**, Dubnium replaces major vanilla rendering bottlenecks with a unified native D3D12 pipeline:

### Unified GPU Sub-Engines (`native/src/gpu/`)

All 8 native engines share common headers (`dx12_gpu_common.h`, `dx12_gpu_d3d.h`) and the `dx12_scene` universal root signature, bindless heap, and `DEFAULT` VRAM + 4-slot `UPLOAD` slab (non-ReBAR friendly):

| Sub-Engine | Pipeline Design | Key Detail |
| :--- | :--- | :--- |
| **`terrain`** | SM 6.5 AS+MS mesh shaders + indirect fallback | NPOT-safe Hi-Z occlusion culling, bitonic translucent sort, `DirectTerrainMesher` 1-pass packed compiler |
| **`entities` & `block_entities`** | Unified shared arena & `gMeshes`/`gSprites` core | Tier A static `DEFAULT` VRAM **32B** `GpuBeInstance` (`ExecuteIndirect`) + Tier B dynamic `UPLOAD` ring **64B** `GpuDynamicPartInstance`; `CULL_BACK` on `CUTOUT_CULL`; exact `maxAbsDiff = 0.000000` parity |
| **`items`** | Reuses `entities` vertex/index arena & `StagingRing` | Saves **20 MB** VRAM, **16 MB** staging ring, and **32 MB** overflow pool cap with lock-free atomic sharing |
| **`particles`** | Instanced GPU expansion | `48B` instances with `snorm16` quaternion vertex-shader billboard expansion |
| **`ui_text`** | Collapsed single `rootSig` + bindless `Texture2D[256]` | PS scissor clipping, cached quad reads (eliminates write-combined `UPLOAD` heap stalls), 512-slot nametag cache |
| **`anim_tex`** | Batched compute atlas animation | Runs directly via compute dispatch (`-Ddx12.gpuAnimTexMinDirty=1` default) with `AtlasAnimFrameCache` deferral |
| **`weather`** | Instanced GPU rain & snow | Replaces vanilla per-column weather geometry submission |

### Frame Pacing, 1% / 0.1% Lows & CPU Efficiency

- **OS Thread Scheduling**: Moves ideal cores off Core 0 (DPC/ISR core) to physical cores `2`/`3`, disables Windows 11 EcoQoS power throttling, and applies symmetric MMCSS `"Games"` priority (`DX12_MAIN_THREAD_MMCSS=1`).
- **Low-Latency Present & Pacing**: Single-owner swapchain (`DX12 Render`), auto-tuned `DX12_MAX_PRESENT_INFLIGHT` (`3` on MUXless hybrid dGPUs, `1` on direct-output dGPUs), plus **Reflex AntiLag-style** low-latency pacing (`native/src/upscale/dx12_reflex*`).
- **Allocation & GC Spike Elimination**: `GpuBufferPoolRetention` keeps pooled staged vertex buffers alive across frames (`-88%` count / `-91%` to `-94%` `[AllocSlow]` stall ms); grow-on-demand `GpuEntityBuffers` cut startup direct memory from `~86 MiB` to `~1.83 MiB`.
- **Work-Conserving Slicers & Budgets**: FIFO `PacketBudget` (`750 µs` budget with `40 ms` starvation flush), client-side `animateTick` & `tickBlockEntities` slicers (default ON), opt-in entity/particle tick slicers, and `SoundEngineDeviceThrottleMixin` (`20 Hz → 1 Hz` device polling).
- **Zero-Overhead Telemetry**: `TimedLockGuard` with zero-QPC `try_lock()` fast path and `RenderProfSpikeLogger` moving OS context-switch / working-set queries strictly onto a `MIN_PRIORITY` background thread.
- **Culling & Fast Paths**: Block-face, cross-species leaves, mangrove roots, enclosed fluid, entity, block-entity, particle, and sign-text culling; `AtlasAnimFrameCache` (~3× faster `anim` tick); ASCII fast-path text measurement; selective NBT reads for LOD caches.

### Inherited Core DirectXmod Features

- Native D3D12 replacement of OpenGL (via Minecraft 26.3 RenderPearl / SDL3 backend hooks)
- **NVIDIA DLSS Super Resolution & Frame Generation** (`DLSS/`) and **Intel XeSS Super Resolution** (`native/third_party/xess/`)
- **FXAA**, **CAS sharpening**, and internal render scaling (`50%–100%`)
- **DXR ray-traced shadows**, **voxel LOD far-distance rendering** (`32–1,024` chunks), and **custom HLSL shader packs** ([FORMAT.md](shaderpacks/FORMAT.md))
- **F10 ITRP offline rendering** (frozen time + sub-pixel jitter + temporal accumulation)

---

## Architecture

```mermaid
flowchart LR
    subgraph MC["Minecraft 26.3 (Java 25 / Fabric)"]
        Game["Game / Level / GUI"]
        Mixins["202 Registered Mixins\n(175 files · culling, budgets, hooks)"]
        Managers["Sub-Engine Managers\nTerrain · Entity/BE · Item\nParticle · AnimTex · UI · Weather"]
        UI["Glass Video Settings\n11 Categories + Search"]
        Compat["Compat & Debug\nSupersededModsGuard\nDx12DebugServer (:26246)"]
        Game --> Mixins --> Managers
        Mixins --> Compat
        Game --> UI
    end

    subgraph Scene["Shared D3D12 Scene Core"]
        Root["dx12_scene Universal Core\nv1.1 Root Sig · 16,384 Bindless Heap\nShared whiteTex · 4-Slot UPLOAD Slab"]
        Async["P33 Async Context\n(up to 8 bundle workers)"]
        PSO["PSO & Shader Cache\n+ Heap Pool"]
        Managers --> Root
        Managers --> Async
        Root --> PSO
    end

    subgraph Native["Native D3D12 Engine (dx12_mc.dll)"]
        JNI["Thin JNI Bridges\n(native/src/jni/)"]
        GPUTerrain["Terrain Engine\nSM 6.5 AS+MS · Hi-Z · Bitonic"]
        GPUWorld["Entity / BE / Item\nShared 32B/64B Arena"]
        GPUFx["Particle · AnimTex\nUI/Text · Weather"]
        Post["DXR Shadows · Reflex\nDLSS / DLSS-FG / XeSS"]
        Root --> JNI
        Async --> JNI
        JNI --> GPUTerrain
        JNI --> GPUWorld
        JNI --> GPUFx
        JNI --> Post
    end

    GPUTerrain --> Swap["Single-Owner D3D12 Swapchain\n(6 buffers · kCommandRingSize = 4)"]
    GPUWorld --> Swap
    GPUFx --> Swap
    Post --> Swap
```

---

## Benchmarks

> [!NOTE]
> Microbenchmark numbers come from `bench/dx12_bench.exe` on an **NVIDIA GeForce RTX 5060** (`1280×720`, non-ReBAR). Live FPS figures were measured in **Minecraft 26.3** (`New World`, `RD=8`, Generational ZGC 4 GB) and vary with CPU load, active sections, render distance, and installed mods.

<table>
  <tr>
    <td align="center" width="20%">
      <strong>309.2 µs</strong><br>
      <sub>Combined Frame Avg<br>(<code>3,234 FPS</code> · <code>dx12_bench</code>)</sub>
    </td>
    <td align="center" width="20%">
      <strong>1,028 FPS</strong><br>
      <sub>Combined 0.1% Low<br>(<code>1% low: 1,263 FPS</code>)</sub>
    </td>
    <td align="center" width="20%">
      <strong>2,201 FPS</strong><br>
      <sub>Live MC 26.3 Avg<br>(<code>RD=8</code> · opt-in slicers)</sub>
    </td>
    <td align="center" width="20%">
      <strong>−91% to −94%</strong><br>
      <sub><code>[AllocSlow]</code> Stall ms<br>(<code>17 → 2</code> startup events)</sub>
    </td>
    <td align="center" width="20%">
      <strong>0.000000</strong><br>
      <sub>BE Parity Max Diff<br>(32B static vs 64B dynamic)</sub>
    </td>
  </tr>
</table>

### Combined Full-Frame Progression (`dx12_bench.exe`, Lower is Better)

Across major architectural passes on RTX 5060 (`full_frame_all_waves+present` — all GPU engines active):

```mermaid
xychart-beta
    title "Combined Full-Frame Average Time (µs, RTX 5060, Lower is Better)"
    x-axis ["Post-Cleanup", "0.1% Lows Pass", "GPU Engine Unification"]
    y-axis "Frame Time (µs)" 0 --> 950
    bar [875.3, 371.5, 309.2]
```

### Individual Engine Speedup vs Baseline (`ab_after_cleanup_clean.json`, Higher is Better)

Computed directly from the paired CPU+GPU `vanilla` vs `gpu` workloads in the `ab_after_cleanup_clean.json` suite:

```mermaid
xychart-beta
    title "GPU-Driven Pipeline Speedup vs Baseline (x, RTX 5060, 1280x720)"
    x-axis ["Entities 200", "Particles 50k", "Particles 10k", "Entities 100", "Particles 2k", "Entities 50", "Chests 500", "Terrain MS 1.2k", "Water 1.2k", "HUD 2k"]
    y-axis "Speedup (x)" 0 --> 12
    bar [10.62, 9.53, 8.50, 5.59, 3.77, 3.46, 3.39, 2.43, 2.32, 1.44]
```

<details>
<summary><b>View detailed benchmark &amp; live QA tables</b></summary>

#### 1. Unified Entity &amp; Block-Entity Engine (RTX 5060, `dx12_bench`)

| Workload | Before (µs) | After (µs) | Delta |
| :--- | ---: | ---: | ---: |
| `E_gpu_50` | `70.9` | `56.8` | **−19.9%** |
| `E_gpu_100` | `86.9` | `72.9` | **−16.1%** |
| `E_gpu_200` | `141.6` | `122.0` | **−13.8%** (`113.7` in P2) |
| `E_cutout_nocull_200` | `115.2` | `86.9` | **−24.6%** |
| `E_cutout_cull_200` | `112.3` | `87.0` | **−22.5%** |
| `Sort_translucent_unsorted_3800` | `58.2` | `54.2` | **−6.9%** |
| `NEW_128s_400p_51k` (vs legacy static) | `332.7` | `35.5` | **9.4× faster** |
| `ui_text_w6` (cached quad read fix) | `230.7` | `7.6` | **−96.7%** |

#### 2. Paired Baseline vs GPU (`ab_after_cleanup_clean.json`, RTX 5060, `1280×720`)

| Workload | Baseline Avg (µs) | GPU Avg (µs) | Speedup |
| :--- | ---: | ---: | ---: |
| `E_gpu_200` (200 entities) | `4,626.5` | `435.6` | **10.62×** |
| `W3_gpu_particles_50k` (50k particles) | `20,429.0` | `2,143.2` | **9.53×** |
| `W3_gpu_particles_10k` (10k particles) | `4,886.1` | `574.8` | **8.50×** |
| `E_gpu_100` (100 entities) | `2,463.6` | `440.9` | **5.59×** |
| `W3_gpu_particles_2k` (2k particles) | `1,252.7` | `332.6` | **3.77×** |
| `E_gpu_50` (50 entities) | `1,340.0` | `387.7` | **3.46×** |
| `W1_gpu_chests_500` (500 chests) | `1,389.7` | `409.7` | **3.39×** |
| `8m. gpu_terrain_mesh_1200` (SM 6.5 AS+MS) | `506.8` | `208.2` | **2.43×** |
| `W2_gpu_water_1200` (1,200 water sections) | `474.8` | `204.6` | **2.32×** |
| `W6_gpu_hud_2000` (2,000 HUD quads) | `414.5` | `287.1` | **1.44×** |

#### 3. Live Minecraft 26.3 Results (`New World`, `RD=8`, ZGC 4 GB)

| Run Configuration | Avg FPS | 1% Low | 0.1% Low | Notes |
| :--- | ---: | ---: | ---: | :--- |
| **Defaults** (`373` sections) | `2,145` | `522` | `287` | `0` mutex contentions, `0` fallbacks, `directMesher 1127/1127` |
| **Opt-in slicers** (`tickSlicer=true`, `1,004` sections) | **`2,201`** | **`580`** (+11.1%) | **`375`** (+30.7%) | `tEnt` −65%, tick −50% |
| **Mixed entity/BE QA** (60 mobs, 25+ chests, shulkers) | `1,445` | `564` | `327` | Only `outline_no_cull` skipped (glowing outline intentionally vanilla) |

> [!TIP]
> **Mechanism-level improvements**: In Wave 2 testing, `GpuBufferPoolRetention` cut `[AllocSlow]` heap-creation stalls from **17 events (`51.77 ms`, max `7.43 ms`)** to **2 startup-only events (`3.26–4.50 ms`)**, while `AtlasAnimFrameCache` cut late tick-spike `anim` cost from `0.39 ms` mean (`0.62 ms` max) to `0.11–0.13 ms` mean (`0.16–0.26 ms` max). Small synthetic batches (e.g., `64` animated sprites or `100` chests) can be dominated by D3D12 submission overhead; GPU wins scale sharply with world density.

</details>

---

## Video Settings UI

Dubnium features a searchable glass-style Video Settings screen (`Dx12VideoSettingsScreen`, accessible via Video Settings or ModMenu) organized into **11 categories**:

| Display & Quality | Performance & Tuning | Visuals & Backend |
| :--- | :--- | :--- |
| **Display** — Resolution, AA, present options | **Optimizations** — Lossless GPU/CPU opts | **Animations** — Per-sprite atlas toggles |
| **Quality** — Render distance, LOD, Hi-Z | **Trash PC** — Aggressive low-end presets | **Particles** — Particle culling & limits |
| **Graphics Enhancements** — DLSS, XeSS, FG, CAS | **Preferences** — HUD overlay, Reflex, prof | **Details** — Terrain & entity detail toggles |
| | | **Shaders** — HLSL shader packs |
| | | **DX Support** — Adapter, tier & backend status |

---

## Requirements & Compatibility

| Requirement | Specification |
| :--- | :--- |
| **OS** | Windows 10 / 11 (x64) |
| **Minecraft** | `26.3` (Mojang official mappings) |
| **Java** | JDK 25 (64-bit) — Generational ZGC recommended |
| **Fabric Loader** | `>= 0.16.0` (built & tested against `0.20.1`) |
| **Fabric API** | `0.169.0+26.3` |
| **GPU** | Direct3D 12–capable GPU (SM 6.5 recommended; NVIDIA/Intel for DLSS/XeSS) |
| **Build Tools** *(optional)* | Visual Studio 2022 Build Tools (MSVC `/MD`), CMake 3.20+, Ninja |

- **Incompatible (`breaks` in `fabric.mod.json`)**: `vulkanmod`, `iris`
- **Auto-Guarded (`SupersededModsGuard`)**: `moreculling` and `betterbiomeblend` are safely neutralized at startup without crashing (`-Ddx12.disableSupersededMods=false` to opt out).
- **Mod Compat Helpers**: Dedicated caching/compat paths for Xaero's Minimap/Radar and Physics Mod; optional ModMenu integration (`modmenu-21.0.3`).

---

## Getting Started

### Installation

Place the built JAR into your Fabric `mods/` directory:

```text
mods/
├── gl4dx12-0.1.0.jar              # Dubnium (mod id: gl4dx12)
├── fabric-api-0.169.0+26.3.jar
└── modmenu-21.0.3.jar             # Optional settings menu shortcut
```

The native backend (`dx12_mc.dll`) is bundled inside the JAR and automatically byte-compared & extracted to `<game_dir>/dx12mod/dx12_mc.dll` on launch.

### Building from Source

#### 1. Rebuild Native DLL (`dx12_mc.dll`) *(optional)*

```powershell
cmd /c 'call "C:\Program Files (x86)\Microsoft Visual Studio\2022\BuildTools\VC\Auxiliary\Build\vcvars64.bat" && cmake --build "native\build" --parallel && copy /y "native\build\bin\dx12_mc.dll" "fabric\src\main\resources\dx12_mc.dll"'
```

If configuring CMake from scratch, pass `-G Ninja -DCMAKE_BUILD_TYPE=Release -DJAVA_HOME="<path-to-jdk-25>"`.

> [!WARNING]
> Always copy `native\build\bin\dx12_mc.dll` to `fabric\src\main\resources\dx12_mc.dll` before running Gradle — otherwise the runtime silently extracts and executes the stale bundled DLL.

#### 2. Build the Fabric Mod & Run Tests

```powershell
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-25.0.4.101-hotspot"
Set-Location fabric
.\gradlew.bat build --no-daemon   # Output: fabric/build/libs/gl4dx12-0.1.0.jar
.\gradlew.bat test --no-daemon    # 82 JUnit 5 test suites
```

---

## Configuration & Flags

Settings persist in **`{game_dir}/config/gl4dx12.properties`** and are editable live inside the Video Settings UI.

| Option | Description | Default |
| :--- | :--- | :---: |
| `aa_mode` | Anti-aliasing (`0` = Off, `1` = FXAA) | `1` |
| `render_scale` | Internal render scale (`50`–`100%`) | `100` |
| `upscale_mode` / `upscale_sharpness` | Upscale filter (`0` = Bilinear, `1` = CAS) & strength (`0`–`100`) | `0` / `60` |
| `dlss_sr` / `dlss_quality` / `dlss_preset` | NVIDIA DLSS Super Resolution, quality mode & preset | `0` / `1` / `11` |
| `dlss_fg` / `frame_gen` | NVIDIA DLSS Frame Generation / custom frame generation | `0` / `0` |
| `xess_sr` / `xess_quality` | Intel XeSS Super Resolution & quality mode | `0` / `1` |
| `lod_enabled` / `lod_distance` | Voxel LOD far-distance rendering (`32`–`1,024` chunks) | `0` / `256` |
| `hzb` / `show_fps` | Hi-Z occlusion culling / in-game FPS overlay | `1` / `1` |
| `reflex_mode` / `reflex_backend` | Low-latency Reflex-style frame pacing | `0` / `0` |

<details>
<summary><b>Environment variables, JVM properties, hotkeys &amp; debug server</b></summary>

#### Native &amp; Runtime Environment Variables

| Variable | Effect |
| :--- | :--- |
| `DX12_PROF=1` | Enable lightweight frame-time profiling (`Dx12RenderProf`) |
| `DX12_LOG_VERBOSE=1` | Verbose diagnostic logging (implies `DX12_PROF=1` on Java side) |
| `DX12_DEBUG=1` | Enable loopback HTTP/1.1 debug &amp; control server (`127.0.0.1:26246`, auto-ON in dev env) |
| `DX12_ASYNC=0` / `DX12_ASYNC_WORKERS=1..8` | Toggle/size P33 parallel bundle recording worker pool (default `8`) |
| `DX12_BUNDLE_MODE=serial` | Force serial command bundle recording |
| `DX12_MAIN_THREAD_MMCSS=0` | Disable MMCSS `"Games"` + above-normal priority on MC's render thread (default `1`) |
| `DX12_MAX_PRESENT_INFLIGHT=N` | Cap in-flight presents (auto-defaults to `3` MUXless hybrid, `1` direct-output) |
| `DX12_COPY_QUEUE=1` | Opt-in dedicated D3D12 `COPY` queue for terrain staging (default `0`, inline copy) |
| `DX12_DRED=1` / `DX12_DEBUG_LAYER=1` | Enable DRED breadcrumbs / D3D12 debug layer (requires Graphics Tools) |
| `DX12_SPIKE_MS=1.0` / `DX12_STACK_SAMPLE=1` | Background spike logger threshold (ms) &amp; periodic stack sampler |
| `DX12_NATIVE_LOG_FILE=<path>` | Redirect native C++ logs and D3D12 callbacks to a file |
| `DX12_DIAG_GREEN=1` / `WHITE=1` / `GRAY=<0..1>` / `WHITE_LIGHT=1` | Diagnostic shader probes |

#### JVM System Properties (`-D`)

| Property | Default | Effect |
| :--- | :---: | :--- |
| `-Ddx12.directMesher` | `true` | 1-pass packed `DirectTerrainMesher` |
| `-Ddx12.sceneTerrainUpload` | `true` | Batched `dx12_scene` slab terrain upload |
| `-Ddx12.retainGpuBufferPool` / `-Ddx12.gpuPoolRetainMax` | `true` / `6` | Retain pooled staged vertex buffers across frames |
| `-Ddx12.animDeferSlice0` | `true` | Defer atlas animation uploads via `AtlasAnimFrameCache` |
| `-Ddx12.gpuAnimTexMinDirty` | `1` | Minimum dirty sprites before GPU compute dispatch |
| `-Ddx12.packetBudget` / `-Ddx12.packetBudgetUs` / `-Ddx12.packetMaxDeferMs` | `true` / `750` / `40` | FIFO client packet-processing time budget |
| `-Ddx12.animateTickSlicer` / `-Ddx12.beTickSlicer` | `true` / `true` | Client-only `animateTick` &amp; `tickBlockEntities` slicers (`8` slices) |
| `-Ddx12.tickSlicer` / `-Ddx12.particleTickSlicer` | `false` / `false` | Opt-in entity &amp; particle tick slicers (`8` slices) |
| `-Ddx12.slicerBudgetUs` | `150` | Per-frame wall-time budget (µs) for slicer drains |
| `-Ddx12.disableSupersededMods` | `true` | Auto-neutralize `moreculling` / `betterbiomeblend` |
| `-Ddx12.entityCutoutCullFix` | `true` | Route `ENTITY_CUTOUT_CULL` to `CULL_BACK` pass |

#### Hotkeys

| Key | Action |
| :--- | :--- |
| **`F10`** | Toggle ITRP offline rendering (frozen time + sub-pixel jitter + temporal accumulation) |

#### Debug Control Server

In Fabric dev environments (or with `DX12_DEBUG=1`), `Dx12DebugServer` exposes a token-authenticated loopback endpoint on `127.0.0.1:26246` (token saved in `<game_dir>/dx12mod/debug-endpoint.json`) with `/health`, `/dx12/diag`, `/dx12/runtime`, `/dx12/config`, `/dx12/log`, `/dx12/command`, and `/dx12/input`.

</details>

---

## Project Layout

<details>
<summary><b>Browse repository structure (19 Java packages · 19 native subdirectories)</b></summary>

```text
Dubnium/
├── fabric/
│   ├── src/main/java/com/xgdt/dx12/
│   │   ├── Dx12Mod.java          # Client entrypoint & F10 hotkey
│   │   ├── ModMenuIntegration.java
│   │   ├── compat/               # SupersededModsGuard, Xaero caches, PhysicsMod helper
│   │   ├── config/               # Dx12Config*, gl4dx12.properties store
│   │   ├── cull/                 # BlockFaceCuller, OcclusionCuller, UberAllocCache
│   │   ├── d3d12/                # Low-level JNA/adapter wrappers
│   │   ├── debug/                # Loopback HTTP/1.1 debug & QA control server
│   │   ├── dx12/                 # Core D3D12 backend, Dx12Native, NativeLibLoader, LOD
│   │   ├── entity/               # GPU entity & static block-entity stores
│   │   ├── gui/                  # Glass UI, 11-tab Dx12VideoSettingsScreen, FPS overlay
│   │   ├── item/                 # GPU item manager & geometry cache
│   │   ├── lod/                  # Voxel LOD cache, codec, coverage, mesher
│   │   ├── mixin/                # 175 Mixin files (202 entries in gl4dx12.mixins.json)
│   │   ├── network/              # PacketBudget FIFO frame pacing
│   │   ├── particle/             # GPU particle manager & extract guard
│   │   ├── shaderpack/           # Custom HLSL shader pack pipeline
│   │   ├── terrain/              # DirectTerrainMesher, GPU terrain manager
│   │   ├── text/                 # ASCII fast paths & text caching helpers
│   │   ├── texture/              # AtlasAnimFrameCache & animated texture toggles
│   │   ├── weather/              # GPU weather config & helpers
│   │   └── world/                # Client tick slicers & world helpers
│   ├── src/main/resources/       # dx12_mc.dll, fabric.mod.json, gl4dx12.mixins.json, lang
│   └── src/test/                 # 82 JUnit 5 test suites
├── native/
│   ├── CMakeLists.txt            # Ninja Release build (MSVC /W3 /utf-8 /MD)
│   └── src/
│       ├── async/                # P33 parallel bundles & ideal-core scheduling
│       ├── device/               # Modular core D3D12 device (dx12_dev_*.cpp)
│       ├── gpu/                  # Shared dx12_gpu_{common,d3d}.h + 8 sub-engines:
│       │   ├── anim_tex/         #   Compute atlas texture animation
│       │   ├── block_entities/   #   Tier A static 32B VRAM BE engine
│       │   ├── entities/         #   Tier B dynamic 64B entity engine + shared arena
│       │   ├── items/            #   GPU items (shares entities arena)
│       │   ├── particles/        #   48B instanced particles
│       │   ├── terrain/          #   SM 6.5 AS+MS, Hi-Z, bitonic sort
│       │   ├── ui_text/          #   Bindless glyphs & HUD quads
│       │   └── weather/          #   GPU rain/snow
│       ├── jni/                  # Thin JNI bridges (jni_bridge*.cpp)
│       ├── memory/               # Heap pool, partitioned descriptor alloc, pending ranges
│       ├── pso_cache/            # Persistent PSO & shader cache (SEH-guarded)
│       ├── rt/                   # DXR ray-traced shadows & BLAS/TLAS scene
│       ├── scene/                # Unified dx12_scene root sig, bindless heap & upload slab
│       ├── shaders/              # HLSL terrain mesh shaders (gpu_terrain_mesh*.hlsl{,i})
│       ├── surface/              # Single-owner swapchain & present pacing
│       └── upscale/              # NVIDIA DLSS / FG, Intel XeSS, Reflex pacing
├── DLSS/                         # NVIDIA NGX SDK headers & release DLLs
├── shaderpacks/                  # Shader pack format spec (FORMAT.md) & docs
└── voxy/                         # Voxy LOD reference implementation
```

</details>

---

## License

- **Code**: [Apache License 2.0](LICENSE)
- **Assets**: [CC0 1.0 Universal](ASSET-LICENSE)
- **Attribution**: See [NOTICE](NOTICE) for copyright and upstream attribution to **DirectXmod** (`366862732/DirectXmod`).
- **Third-Party SDKs**: NVIDIA NGX / DLSS (`DLSS/`) and Intel XeSS headers (`native/third_party/xess/`) remain subject to their respective vendor license terms.

<div align="center">
  <br>
  <sub><a href="#dubnium">↑ Back to top</a></sub>
</div>
