using System;
using UnityEngine;

namespace ValDroid
{
    // Respond only to Android/Unity's actual memory-pressure notification. This avoids forcing
    // expensive collections during ordinary scene loading or every frame.
    internal static class UltraLiteMemoryGuard
    {
        static bool s_Enabled;
        static bool s_UnloadInFlight;
        static float s_LastCleanup = -30f;

        internal static void Initialize()
        {
            int value;
            s_Enabled = int.TryParse(Environment.GetEnvironmentVariable("VALDROID_ULTRA_LITE"), out value)
                        && value == 1;
            if (!s_Enabled)
                return;
            Application.lowMemory += OnLowMemory;
            ApplyLowMemoryQuality();
            Debug.Log("VALDROID Ultra Lite: startup profile applied (mipLimit=5, streamingBudget=48MB, asyncUploadBuffer=2MB); memory-pressure guard armed");
        }


        static void ApplyLowMemoryQuality()
        {
            // Apply before the first scene load as well as after quality changes and OS pressure.
            // Aggressive mip reduction: discard five highest-resolution mip levels where present.
            // Unity's limit only affects mipmapped 2D textures; it cannot shrink meshes,
            // cubemaps, render targets, non-mipmapped textures, or CPU-side bundle allocations.
            QualitySettings.globalTextureMipmapLimit = Math.Max(5, QualitySettings.globalTextureMipmapLimit);

            // Enable Unity's mip streaming for assets imported with streaming enabled.
            // Keep the budget deliberately small for this 3 GB physical-RAM tier.
            QualitySettings.streamingMipmapsActive = true;
            QualitySettings.streamingMipmapsMemoryBudget = 48f;
            QualitySettings.streamingMipmapsMaxLevelReduction = Math.Max(4, QualitySettings.streamingMipmapsMaxLevelReduction);
            QualitySettings.streamingMipmapsMaxFileIORequests = Math.Min(16, QualitySettings.streamingMipmapsMaxFileIORequests);
            QualitySettings.streamingMipmapsRenderersPerFrame = Math.Min(64, QualitySettings.streamingMipmapsRenderersPerFrame);

            // Keep the async GPU upload ring at Unity's 2 MB minimum and spread uploads
            // across the smallest supported time slice to limit transient upload pressure.
            QualitySettings.asyncUploadBufferSize = 2;
            QualitySettings.asyncUploadTimeSlice = 1;
            QualitySettings.shadows = ShadowQuality.Disable;
            QualitySettings.shadowDistance = 0f;
            QualitySettings.pixelLightCount = 0;
            QualitySettings.antiAliasing = 0;
            QualitySettings.softParticles = false;
            QualitySettings.realtimeReflectionProbes = false;
        }

        static void OnLowMemory()
        {
            if (!s_Enabled || s_UnloadInFlight || Time.realtimeSinceStartup - s_LastCleanup < 30f)
                return;
            s_LastCleanup = Time.realtimeSinceStartup;
            s_UnloadInFlight = true;
            try
            {
                ApplyLowMemoryQuality();
                Debug.Log("VALDROID Ultra Lite: OS memory pressure; unloading unused Unity assets");
                Resources.UnloadUnusedAssets().completed += _ =>
                {
                    try
                    {
                        GC.Collect();
                        Debug.Log("VALDROID Ultra Lite: unused assets released after memory-pressure event");
                    }
                    catch (Exception e)
                    {
                        Debug.Log("VALDROID Ultra Lite: cleanup warning " + e.GetType().Name);
                    }
                    finally
                    {
                        s_UnloadInFlight = false;
                    }
                };
            }
            catch (Exception e)
            {
                s_UnloadInFlight = false;
                Debug.Log("VALDROID Ultra Lite: cleanup failed " + e.GetType().Name);
            }
        }
    }
}
