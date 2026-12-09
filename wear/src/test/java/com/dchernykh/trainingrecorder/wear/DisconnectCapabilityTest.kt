package com.dchernykh.trainingrecorder.wear

import com.dchernykh.trainingrecorder.core.connector.CredentialContract
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DisconnectCapabilityTest {
    @Test
    fun theWatchDeclaresTheCapabilityThePhoneAsksFor() {
        // Spelt twice, once in a resource and once in Kotlin, because a resource
        // cannot name a constant. A typo in either would hide Disconnect from
        // every rider, with nothing anywhere to say why.
        val declared = File("src/main/res/values/wear.xml").readText()

        assertTrue(declared.contains("<item>${CredentialContract.DISCONNECT_CAPABILITY}</item>"))
    }

    @Test
    fun theReleaseBuildKeepsTheDeclaration() {
        // Nothing in the code refers to the list - the Wearable library reads it
        // by name - so resource shrinking removes it unless told not to. Version
        // 0.18.0 shipped that way, and no phone ever offered Disconnect. The
        // keep has to live in res/raw: the same attribute on the values file
        // was ignored.
        val keep = File("src/main/res/raw/keep.xml").readText()

        assertTrue(keep.contains("@array/android_wear_capabilities"))
    }
}
