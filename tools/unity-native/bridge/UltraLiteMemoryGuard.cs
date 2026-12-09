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
            Debug.Log("VALDROID Ultra Lite: memory-pressure guard armed");
        }


        static void OnLowMemory()
        {
            if (!s_Enabled || s_UnloadInFlight || Time.realtimeSinceStartup - s_LastCleanup < 30f)
                return;
            s_LastCleanup = Time.realtimeSinceStartup;
            s_UnloadInFlight = true;
            try
            {
                // Keep the lowest texture tier even if the game changes quality after a scene load.
                QualitySettings.globalTextureMipmapLimit = Math.Max(3, QualitySettings.globalTextureMipmapLimit);
                QualitySettings.shadows = ShadowQuality.Disable;
                QualitySettings.shadowDistance = 0f;
                QualitySettings.pixelLightCount = 0;
                QualitySettings.antiAliasing = 0;
                QualitySettings.softParticles = false;
                QualitySettings.realtimeReflectionProbes = false;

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
