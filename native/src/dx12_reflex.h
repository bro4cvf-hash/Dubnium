#pragma once

// Reflex AntiLag low-latency frame pacing for DirectX 12.
//
// Backends:
//   - Native NVIDIA Reflex via dynamically loaded nvapi64.dll (zero link dependency)
//   - Vendor-neutral software scheduler (QPC + high-res waitable timer + D3D12 fence
//     completion tracking + DXGI waitable swapchain max frame latency = 1)
//
// Mode values:
//   0 = Off
//   1 = On
//   2 = On + Boost
//
// Backend values:
//   0 = Auto (native NVIDIA Reflex if available, otherwise software scheduler)
//   1 = Force Software Scheduler

#include <cstdint>
#include <string>

#include <d3d12.h>

namespace dx12mc {

// Matches NVIDIA NV_LATENCY_MARKER_TYPE ordinals.
enum ReflexMarkerType : int {
    REFLEX_MARKER_SIMULATION_START   = 0,
    REFLEX_MARKER_SIMULATION_END     = 1,
    REFLEX_MARKER_RENDERSUBMIT_START = 2,
    REFLEX_MARKER_RENDERSUBMIT_END   = 3,
    REFLEX_MARKER_PRESENT_START      = 4,
    REFLEX_MARKER_PRESENT_END        = 5,
    REFLEX_MARKER_INPUT_SAMPLE       = 6,
};

struct ReflexConfig {
    int mode = 0;       // 0=Off, 1=On, 2=On+Boost
    int backend = 0;    // 0=Auto, 1=Force Software
    int offsetUs = 0;   // Manual alignment offset for software scheduler (-2000..+2000 us)
    int fpsLimit = 0;   // 0 or >=260 = unlimited
};

// Lifecycle (called from dx12_device.cpp).
void reflexInitForDevice(ID3D12Device* device);
// Disable sleep mode and drop device reference while ID3D12Device is still alive.
void reflexDetachDevice();
// Unload NVAPI after ID3D12Device has been released.
void reflexShutdown();

// Configuration pushed from Java / Video Settings UI.
void reflexSetConfig(const ReflexConfig& cfg);
ReflexConfig reflexGetConfig();

// True when Reflex mode != 0 (either native NVAPI or software scheduler is active).
bool reflexIsActive();
// True when the vendor-neutral software scheduler is the active backend.
bool reflexIsSoftwareActive();
// True when native NVIDIA Reflex (NVAPI) was initialized and is usable on this GPU.
bool reflexIsNvapiAvailable();
// True when native NVIDIA Reflex is currently active (mode != 0 && using NVAPI).
bool reflexIsNvapiActive();

// Monotonic revision incremented whenever desired swapchain max frame latency changes.
uint32_t reflexLatencyRevision();
// Returns 1 when low-latency swapchain depth is desired, else defaultMaxLatency.
unsigned int reflexDesiredMaxFrameLatency(unsigned int defaultMaxLatency);

// Called at the very start of a frame (before input polling & simulation).
// Runs either NvAPI_D3D_Sleep or the software Just-in-Time sleep, then emits
// SIMULATION_START and increments the active frame ID.
void reflexBeginFrame(int fpsLimit);

// Emits a latency marker for the current main-thread frame (or explicit frameId).
void reflexMark(ReflexMarkerType marker);
void reflexMarkForFrame(ReflexMarkerType marker, uint64_t frameId);

// Snapshots the current frame ID before handing off to the async render thread,
// emitting RENDERSUBMIT_END on the main thread and returning the snapshotted ID.
uint64_t reflexOnCommandsReady();
// Returns the frame ID currently being submitted/presented by the render thread.
uint64_t reflexSubmittedFrameId();

// Records the D3D12 queue fence value for the just-submitted frame so the
// software scheduler can track real GPU completion times without stalling.
void reflexRecordSubmitFence(uint64_t frameId, uint64_t fenceValue);

// Returns a concise single-line status string for the Video Settings UI.
std::string reflexStatusText();

// Updates optional waitable-swapchain handle owned by the active surface so the
// software scheduler can pace directly against DXGI when enabled.
void reflexWaitSurfaceLatencyHandle(void* waitableHandle);

}  // namespace dx12mc
