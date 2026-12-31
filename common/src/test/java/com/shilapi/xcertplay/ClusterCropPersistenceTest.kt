package com.shilapi.xcertplay

import android.content.Context
import com.shilapi.xcertplay.instrument.fly.FlyClusterCropSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ClusterCropPersistenceTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE)

    @Test fun aFreshInstallReadsTheNewDefaultWithoutWritingAMigrationFlag() {
        prefs.edit().clear().commit()
        val loaded = AirPlayPersistence.loadClusterCropSettings(context)
        assertEquals(140, loaded.zoomPercent)
        assertEquals(35, loaded.centerUPercent)
        assertEquals(50, loaded.centerVPercent)
        assertFalse(prefs.contains("cluster_crop_zoom_percent"))
        assertFalse(prefs.contains("cluster_crop_zoom_v140_migrated"))
    }

    @Test fun anUntouchedLegacyDefaultIsRewrittenOnce() {
        prefs.edit().clear().commit()
        prefs.edit()
            .putInt("cluster_crop_zoom_percent", 150)
            .putInt("cluster_crop_center_u_percent", 35)
            .putInt("cluster_crop_center_v_percent", 50)
            .commit()
        val loaded = AirPlayPersistence.loadClusterCropSettings(context)
        assertEquals(140, loaded.zoomPercent)
        assertEquals(140, prefs.getInt("cluster_crop_zoom_percent", -1))
        assertTrue(prefs.getBoolean("cluster_crop_zoom_v140_migrated", false))
        prefs.edit().putInt("cluster_crop_zoom_percent", 150).commit()
        val again = AirPlayPersistence.loadClusterCropSettings(context)
        assertEquals(150, again.zoomPercent)
    }

    @Test fun aCustomCropIsLeftAlone() {
        prefs.edit().clear().commit()
        prefs.edit()
            .putInt("cluster_crop_zoom_percent", 160)
            .putInt("cluster_crop_center_u_percent", 40)
            .putInt("cluster_crop_center_v_percent", 50)
            .commit()
        val loaded = AirPlayPersistence.loadClusterCropSettings(context)
        assertEquals(160, loaded.zoomPercent)
        assertEquals(40, loaded.centerUPercent)
        assertTrue(prefs.getBoolean("cluster_crop_zoom_v140_migrated", false))
    }

    @Test fun aCropSavedByTheNewVersionIsNotMigratedLater() {
        prefs.edit().clear().commit()
        AirPlayPersistence.saveClusterCropSettings(
            context,
            FlyClusterCropSettings(zoomPercent = 150, centerUPercent = 35, centerVPercent = 50),
        )
        val loaded = AirPlayPersistence.loadClusterCropSettings(context)
        assertEquals(150, loaded.zoomPercent)
    }

    @Test fun customWidthAndHeightRangePersistAcrossLoads() {
        prefs.edit().clear().commit()
        AirPlayPersistence.saveClusterCropSettings(
            context,
            FlyClusterCropSettings(
                zoomPercent = 125,
                centerUPercent = 42,
                centerVPercent = 55,
                widthPercent = 60,
                heightPercent = 80,
            ),
        )
        val loaded = AirPlayPersistence.loadClusterCropSettings(context)
        assertEquals(60, loaded.widthPercent)
        assertEquals(80, loaded.heightPercent)
        assertEquals(42, loaded.centerUPercent)
        assertEquals(55, loaded.centerVPercent)
    }
}
