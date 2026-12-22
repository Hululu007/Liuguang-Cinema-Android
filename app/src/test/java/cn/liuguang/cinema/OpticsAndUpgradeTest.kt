package cn.liuguang.cinema

import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.ui.*
import org.junit.Assert.*
import org.junit.Test

class OpticsAndUpgradeTest {
    @Test fun fourFormFactorOpticsSpecsAreDistinctAndWellCalibrated() {
        val phone = OpticsDeviceSpec.forDevice(Layout(390.dp, 860.dp, LayoutMode.Phone, false, "中"))
        val tablet = OpticsDeviceSpec.forDevice(Layout(1024.dp, 768.dp, LayoutMode.Tablet, false, "中"))
        val foldFlat = OpticsDeviceSpec.forDevice(
            Layout(820.dp, 900.dp, LayoutMode.Tablet, false, "中"),
            FoldOpticsState(present = true, posture = FoldPosture.Flat, vertical = true, creaseStartDp = 408.dp, creaseEndDp = 412.dp)
        )
        val foldHalf = OpticsDeviceSpec.forDevice(
            Layout(820.dp, 900.dp, LayoutMode.Tablet, false, "中"),
            FoldOpticsState(present = true, posture = FoldPosture.HalfOpenedTabletop, vertical = false, creaseStartDp = 448.dp, creaseEndDp = 452.dp)
        )
        val tv = OpticsDeviceSpec.forDevice(Layout(1920.dp, 1080.dp, LayoutMode.Tv, false, "中"))

        assertEquals(OpticsFormFactor.Phone, phone.formFactor)
        assertEquals(OpticsFormFactor.Tablet, tablet.formFactor)
        assertEquals(OpticsFormFactor.Foldable, foldFlat.formFactor)
        assertEquals(OpticsFormFactor.Foldable, foldHalf.formFactor)
        assertEquals(OpticsFormFactor.Tv, tv.formFactor)

        // TV must disable tilt sensors completely and emphasize focus spotlight + rim clarity.
        assertEquals(0f, tv.tiltGain, 0.0001f)
        assertTrue(tv.focusSpotlight > phone.focusSpotlight)
        assertTrue(tv.rimGain > tablet.rimGain)

        // Tablet enables hover optics and wider ambient glow with gentler tilt than Phone.
        assertTrue(tablet.hoverEnabled)
        assertFalse(phone.hoverEnabled)
        assertTrue(tablet.ambientRadiusScale > phone.ambientRadiusScale)
        assertTrue(tablet.tiltGain < phone.tiltGain)

        // Foldable attenuates light along crease, stronger in half-opened posture.
        assertTrue(foldFlat.creaseAttenuation > 0f)
        assertTrue(foldHalf.creaseAttenuation > foldFlat.creaseAttenuation)
        val atCrease = opticsCreaseFalloff(410f, 408f, 412f, 0.48f, 40f)
        val farFromCrease = opticsCreaseFalloff(500f, 408f, 412f, 0.48f, 40f)
        assertEquals(0.52f, atCrease, 0.01f)
        assertEquals(1f, farFromCrease, 0.0001f)
    }

    @Test fun updateDialogPromptPolicyHonorsSkipVersionAndNeverCheck() {
        val v322 = UpdateOffer("v3.2.2")
        val v323 = UpdateOffer("v3.2.3")
        val current = 30201

        assertTrue(autoCheckAllowed(enabled = true, privateMode = false, online = true, neverCheck = false))
        assertFalse(autoCheckAllowed(enabled = true, privateMode = false, online = true, neverCheck = true))
        assertFalse(autoCheckAllowed(enabled = false, privateMode = false, online = true, neverCheck = false))

        // Normal newer version prompts automatically.
        assertTrue(shouldPromptUpdate(v322, current, skippedCode = 0, neverCheck = false, manual = false))
        // Skipped version suppresses auto-prompt for that version, but NOT for a higher version or manual check.
        assertFalse(shouldPromptUpdate(v322, current, skippedCode = v322.version.code, neverCheck = false, manual = false))
        assertTrue(shouldPromptUpdate(v323, current, skippedCode = v322.version.code, neverCheck = false, manual = false))
        assertTrue(shouldPromptUpdate(v322, current, skippedCode = v322.version.code, neverCheck = false, manual = true))
        // Never-check suppresses auto-prompt, but manual check still prompts.
        assertFalse(shouldPromptUpdate(v322, current, skippedCode = 0, neverCheck = true, manual = false))
        assertTrue(shouldPromptUpdate(v322, current, skippedCode = 0, neverCheck = true, manual = true))
        // Same or older version never prompts.
        assertFalse(shouldPromptUpdate(UpdateOffer("v3.2.1"), current, skippedCode = 0, neverCheck = false, manual = true))
    }
}
