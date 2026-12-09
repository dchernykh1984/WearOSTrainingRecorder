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
}
