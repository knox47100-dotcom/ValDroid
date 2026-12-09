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
            Debug.Log("VALDROID Ultra Lite: startup low-memory quality applied; memory-pressure guard armed");
        }


        static void ApplyLowMemoryQuality()
        {
            // Apply before the first scene load as well as after quality changes and OS pressure.
            QualitySettings.globalTextureMipmapLimit = Math.Max(3, QualitySettings.globalTextureMipmapLimit);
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
