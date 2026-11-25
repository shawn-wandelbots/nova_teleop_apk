# Headset capabilities (measured)

Measured on 2026-11-26 with the Khronos `hello_xr` sample (Vulkan, debug build, stock Khronos
OpenXR loader built from OpenXR-SDK-Source), logger patched to print at info level.

| Item | Value |
|---|---|
| System name | PICO 4 Ultra Enterprise HMD |
| Model / device | A9210 / sparrow |
| PICO OS | 5.11.2 (Android 14, API 34) |
| OpenXR runtime package | com.pico.xr.openxr_runtime 2.2.0 |
| Runtime | Pico XRRuntime, version 123.18208.0 |
| View configuration | PRIMARY_STEREO |
| Environment blend modes | OPAQUE, ALPHA_BLEND |

## Findings

- The stock Khronos loader works: instance and session are created without PICO's own SDK.
- Passthrough is offered: `XR_FB_passthrough` and the ALPHA_BLEND blend mode are present.
- `XR_BD_body_tracking` is NOT offered on this OS version. PICO's documentation names
  OS 5.13.0 or newer for it.
- Controllers: `XR_BD_controller_interaction` is present. Hand tracking: `XR_EXT_hand_tracking`.

## Extensions reported (52)

```
XR_BD_controller_interaction
XR_EPIC_view_configuration_fov
XR_EXT_active_action_set_priority
XR_EXT_composition_layer_inverted_alpha
XR_EXT_debug_utils
XR_EXT_eye_gaze_interaction
XR_EXT_future
XR_EXT_hand_interaction
XR_EXT_hand_tracking
XR_EXT_local_floor
XR_EXT_palm_pose
XR_EXT_performance_settings
XR_EXT_user_presence
XR_EXT_uuid
XR_EXT_view_configuration_depth_range
XR_EXTX_overlay
XR_FB_composition_layer_alpha_blend
XR_FB_composition_layer_image_layout
XR_FB_composition_layer_secure_content
XR_FB_composition_layer_settings
XR_FB_display_refresh_rate
XR_FB_foveation
XR_FB_foveation_configuration
XR_FB_foveation_vulkan
XR_FB_passthrough
XR_FB_space_warp
XR_FB_swapchain_update_state
XR_FB_swapchain_update_state_android_surface
XR_FB_swapchain_update_state_opengl_es
XR_FB_swapchain_update_state_vulkan
XR_FB_triangle_mesh
XR_KHR_android_create_instance
XR_KHR_android_surface_swapchain
XR_KHR_android_thread_settings
XR_KHR_composition_layer_color_scale_bias
XR_KHR_composition_layer_cube
XR_KHR_composition_layer_cylinder
XR_KHR_composition_layer_depth
XR_KHR_composition_layer_equirect
XR_KHR_composition_layer_equirect2
XR_KHR_convert_timespec_time
XR_KHR_loader_init
XR_KHR_loader_init_android
XR_KHR_maintenance1
XR_KHR_opengl_es_enable
XR_KHR_vulkan_enable
XR_KHR_vulkan_enable2
XR_KHR_vulkan_swapchain_format_list
XR_META_foveation_eye_tracked
XR_META_vulkan_swapchain_create_info
XR_MND_headless
XR_MSFT_composition_layer_reprojection
```

## After updating to PICO OS 5.15.7 (same day)

Runtime version 112.22304.0, 69 extensions, none removed. Blend modes unchanged.
`XR_BD_body_tracking` is now offered. Newly listed:

```
XR_BD_body_tracking
XR_BD_future_progress
XR_BD_spatial_anchor
XR_BD_spatial_anchor_sharing
XR_BD_spatial_mesh
XR_BD_spatial_plane
XR_BD_spatial_scene
XR_BD_spatial_sensing
XR_EXT_frame_synthesis
XR_EXT_interaction_render_model
XR_EXT_render_model
XR_EXT_spatial_anchor
XR_EXT_spatial_entity
XR_EXT_spatial_persistence
XR_EXT_spatial_persistence_operations
XR_EXT_spatial_plane_tracking
XR_KHR_locate_spaces
```
