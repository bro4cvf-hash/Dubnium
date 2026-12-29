cmake_minimum_required(VERSION 3.20)
project(dx12_mc LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# ---- 输出 ----
set(CMAKE_RUNTIME_OUTPUT_DIRECTORY ${CMAKE_BINARY_DIR}/bin)
set(CMAKE_LIBRARY_OUTPUT_DIRECTORY ${CMAKE_BINARY_DIR}/bin)

# ---- JNI 头文件（JDK）----
if(NOT DEFINED JAVA_HOME)
    set(JAVA_HOME "C:/Program Files/Java/jdk-26-openjdk/jdk-26")
endif()
include_directories("${JAVA_HOME}/include" "${JAVA_HOME}/include/win32")

# ---- DirectX / Windows SDK ----
# d3d12.lib、dxgi.lib 由 MSVC 的 Windows SDK 环境自动提供。

# ---- NVIDIA NGX（DLSS）SDK ----
# 头文件 + 动态 CRT 版加载器库（nvsdk_ngx_d.lib）：本工程用 /MD，静态 CRT 版
# （nvsdk_ngx_s.lib）会触发 LNK2038 运行库不匹配。加载器把 NGX 链进 dx12_mc.dll，
# 未配置 App ID 时不会产生额外 DLL 依赖，只在显式初始化时返回失败。
set(NGX_ROOT "${CMAKE_SOURCE_DIR}/../DLSS")
include_directories("${NGX_ROOT}/include")

# ---- Intel XeSS SDK（超分） ----
# 只使用头文件；libxess.dll 运行时动态加载（LoadLibraryW），不产生链接依赖。
include_directories("${CMAKE_SOURCE_DIR}/third_party/xess/include")

add_library(dx12_mc SHARED
    src/memory/dx12_descriptor_allocator.cpp
    src/device/dx12_dev_state.cpp
    src/device/dx12_dev_destroyer.cpp
    src/device/dx12_dev_buffer_pool.cpp
    src/device/dx12_dev_flush.cpp
    src/device/dx12_dev_logging.cpp
    src/device/dx12_dev_init.cpp
    src/device/dx12_dev_destroy.cpp
    src/device/dx12_dev_queries.cpp
    src/device/dx12_dev_resources.cpp
    src/device/dx12_dev_resources_view.cpp
    src/device/dx12_dev_barriers.cpp
    src/device/dx12_dev_cmd_begin.cpp
    src/device/dx12_dev_cmd_submit.cpp
    src/device/dx12_dev_cmd_fence.cpp
    src/device/dx12_dev_cmd_copy.cpp
    src/device/dx12_dev_views_clear.cpp
    src/device/dx12_dev_tex_copy.cpp
    src/device/dx12_dev_tex_copy_extra.cpp
    src/device/dx12_dev_renderpass.cpp
    src/device/dx12_dev_renderpass_end.cpp
    src/device/dx12_dev_pso_convert.cpp
    src/device/dx12_dev_pso_dxc.cpp
    src/device/dx12_dev_pso_gfx_rs.cpp
    src/device/dx12_dev_pso_gfx_layout.cpp
    src/device/dx12_dev_pso_gfx.cpp
    src/device/dx12_dev_compute.cpp
    src/device/dx12_dev_draw_state.cpp
    src/device/dx12_dev_descriptors_push_a.cpp
    src/device/dx12_dev_descriptors_push_b.cpp
    src/device/dx12_dev_draw_heap.cpp
    src/device/dx12_dev_draw_indirect.cpp
    src/device/dx12_dev_debug_readback_tex.cpp
    src/device/dx12_dev_debug_readback_buf.cpp
    src/device/dx12_dev_blit.cpp
    src/device/dx12_dev_blit_bind.cpp
    src/device/dx12_dev_framegen.cpp
    src/device/dx12_dev_framegen_draw.cpp
    src/device/dx12_dev_render_thread_ring.cpp
    src/device/dx12_dev_render_thread_finish.cpp
    src/device/dx12_dev_render_thread.cpp
    src/device/dx12_dev_async_api.cpp
    src/upscale/ngx_dlss.cpp
    src/upscale/ngx_dlss_render.cpp
    src/upscale/ngx_dlss_render_resources.cpp
    src/upscale/ngx_dlss_render_features.cpp
    src/upscale/ngx_dlss_render_capture.cpp
    src/upscale/ngx_dlss_render_eval.cpp
    src/upscale/ngx_dlss_render_present.cpp
    src/upscale/xess_render.cpp
    src/upscale/xess_render_runtime.cpp
    src/upscale/dx12_reflex.cpp
    src/upscale/dx12_reflex_nvapi.cpp
    src/upscale/dx12_reflex_scheduler.cpp
    src/rt/dx12_raytracing.cpp
    src/rt/dx12_raytracing_smoke_setup.cpp
    src/rt/dx12_raytracing_smoke.cpp
    src/rt/dx12_raytracing_demo_scene.cpp
    src/rt/dx12_raytracing_demo_init.cpp
    src/rt/dx12_rt_scene.cpp
    src/rt/dx12_rt_scene_pipeline.cpp
    src/rt/dx12_rt_scene_accel.cpp
    src/async/dx12_async_executor.cpp
    src/async/dx12_async_bundle.cpp
    src/async/dx12_async_descriptor.cpp
    src/async/dx12_async_fence.cpp
    src/async/dx12_async_fence_wait.cpp
    src/jni/jni_bridge.cpp
    src/jni/jni_bridge_p3.cpp
    src/jni/jni_bridge_p3_query_async.cpp
    src/jni/jni_bridge_p4.cpp
    src/surface/dx12_surface.cpp
    src/surface/dx12_surface_swapchain.cpp
    src/surface/dx12_surface_configure.cpp
    src/surface/dx12_surface_present.cpp
    src/surface/dx12_surface_blit.cpp
    src/surface/dx12_surface_readback.cpp
    src/jni/jni_bridge_p5.cpp
    src/jni/jni_bridge_p5_present.cpp
    src/jni/jni_bridge_p5_readback.cpp
    src/jni/jni_bridge_p6.cpp
    src/jni/jni_bridge_p33.cpp
    src/jni/jni_bridge_p33_partition.cpp
    src/jni/jni_bridge_p33_partition_shared.cpp
    src/jni/jni_bridge_p33_fence.cpp
    src/jni/jni_bridge_p33_sync.cpp
    src/jni/jni_bridge_p68.cpp
    src/jni/jni_bridge_p69.cpp
    src/gpu/terrain/dx12_gpu_terrain.cpp
    src/gpu/terrain/dx12_gpu_terrain_alloc.cpp
    src/gpu/terrain/dx12_gpu_terrain_cull.cpp
    src/gpu/terrain/dx12_gpu_terrain_cull_desc.cpp
    src/gpu/terrain/dx12_gpu_terrain_ext_copy.cpp
    src/gpu/terrain/dx12_gpu_terrain_helpers.cpp
    src/gpu/terrain/dx12_gpu_terrain_hiz.cpp
    src/gpu/terrain/dx12_gpu_terrain_pipelines.cpp
    src/gpu/terrain/dx12_gpu_terrain_render.cpp
    src/gpu/terrain/dx12_gpu_terrain_render_indirect.cpp
    src/gpu/terrain/dx12_gpu_terrain_render_mesh.cpp
    src/gpu/terrain/dx12_gpu_terrain_upload.cpp
    src/gpu/terrain/dx12_gpu_terrain_mesh.cpp
    src/jni/jni_bridge_gpu_terrain.cpp
    src/gpu/entities/dx12_gpu_entities.cpp
    src/gpu/entities/dx12_gpu_entities_helpers.cpp
    src/gpu/entities/dx12_gpu_entities_staging.cpp
    src/gpu/entities/dx12_gpu_entities_rootsig.cpp
    src/gpu/entities/dx12_gpu_entities_pipelines.cpp
    src/gpu/entities/dx12_gpu_entities_mesh.cpp
    src/gpu/entities/dx12_gpu_entities_render.cpp
    src/gpu/entities/dx12_gpu_entities_shadows.cpp
    src/gpu/entities/dx12_gpu_entities_sort.cpp
    src/gpu/entities/dx12_gpu_entities_static.cpp
    src/gpu/entities/dx12_gpu_entities_pose.cpp
    src/gpu/entities/dx12_gpu_entities_cull.cpp
    src/jni/jni_bridge_gpu_entities.cpp
    src/gpu/block_entities/dx12_gpu_be.cpp
    src/gpu/block_entities/dx12_gpu_be_pipelines.cpp
    src/gpu/block_entities/dx12_gpu_be_sections.cpp
    src/gpu/block_entities/dx12_gpu_be_render.cpp
    src/gpu/block_entities/dx12_gpu_be_draw.cpp
    src/jni/jni_bridge_gpu_be.cpp
    src/gpu/particles/dx12_gpu_particles.cpp
    src/gpu/particles/dx12_gpu_particles_pipelines.cpp
    src/gpu/particles/dx12_gpu_particles_render.cpp
    src/jni/jni_bridge_gpu_particles.cpp
    src/gpu/items/dx12_gpu_items.cpp
    src/gpu/items/dx12_gpu_items_arena.cpp
    src/gpu/items/dx12_gpu_items_pipelines.cpp
    src/gpu/items/dx12_gpu_items_mesh.cpp
    src/gpu/items/dx12_gpu_items_render.cpp
    src/jni/jni_bridge_gpu_items.cpp
    src/gpu/anim_tex/dx12_gpu_anim_tex.cpp
    src/gpu/anim_tex/dx12_gpu_anim_tex_pipeline.cpp
    src/gpu/anim_tex/dx12_gpu_anim_tex_dispatch.cpp
    src/jni/jni_bridge_gpu_anim_tex.cpp
    src/gpu/ui_text/dx12_gpu_ui_text.cpp
    src/gpu/ui_text/dx12_gpu_ui_text_pipeline.cpp
    src/gpu/ui_text/dx12_gpu_ui_text_render.cpp
    src/jni/jni_bridge_gpu_ui_text.cpp
    src/gpu/weather/dx12_gpu_weather.cpp
    src/gpu/weather/dx12_gpu_weather_pipeline.cpp
    src/jni/jni_bridge_gpu_weather.cpp
    src/pso_cache/dx12_pso_cache.cpp
    src/pso_cache/dx12_pso_cache_io.cpp
    src/pso_cache/dx12_pso_cache_hash.cpp
    src/pso_cache/dx12_pso_cache_flush.cpp
    src/pso_cache/dx12_pso_cache_shader.cpp
    src/pso_cache/dx12_pso_cache_keys.cpp
    src/pso_cache/dx12_pso_cache_pipeline.cpp
    src/pso_cache/dx12_pso_cache_selftest.cpp
    src/pso_cache/dx12_pso_cache_selftest_extra.cpp
    src/memory/dx12_heap_pool.cpp
    src/memory/dx12_heap_pool_suballoc.cpp
    src/memory/dx12_heap_pool_trim.cpp
    src/memory/dx12_heap_pool_selftest.cpp
    src/scene/dx12_scene.cpp
    src/scene/dx12_scene_core.cpp
    src/scene/dx12_scene_shared_core.cpp
    src/scene/dx12_scene_copies.cpp
    src/scene/dx12_scene_upload.cpp
    src/scene/dx12_scene_commands.cpp
    src/scene/dx12_scene_framegraph.cpp
    src/jni/jni_bridge_scene.cpp
)

target_include_directories(dx12_mc PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/src"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/async"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/device"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/gpu"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/gpu/anim_tex"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/gpu/block_entities"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/gpu/entities"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/gpu/items"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/gpu/particles"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/gpu/terrain"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/gpu/ui_text"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/gpu/weather"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/jni"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/memory"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/pso_cache"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/rt"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/scene"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/surface"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/upscale"
)


# d3dcompiler：D3DCompile 把 HLSL 编译为 DXBC（vs_5_1/ps_5_1）
target_link_libraries(dx12_mc PRIVATE d3d12 dxgi d3dcompiler
    "${NGX_ROOT}/lib/Windows_x86_64/x64/nvsdk_ngx_d.lib")

# 警告级别 + 强制源文件按 UTF-8 解析（源码含中文注释，避免 GBK 代码页误读）
if(MSVC)
    target_compile_options(dx12_mc PRIVATE /W3 /utf-8
        $<$<CONFIG:Release>:/Gy /GL /arch:AVX2>)
    target_link_options(dx12_mc PRIVATE
        $<$<CONFIG:Release>:/LTCG /OPT:REF /OPT:ICF>)
endif()
