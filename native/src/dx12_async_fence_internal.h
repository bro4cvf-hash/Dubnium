#pragma once

#include "dx12_async_fence.h"

namespace dx12mc {

UINT64 nowMsSteady();
void retireFenceEvent(const AsyncFenceManager* owner, HANDLE handle, UINT64 armedFenceValue);
void closeRetiredFenceEventsFor(const AsyncFenceManager* owner);

}  // namespace dx12mc
