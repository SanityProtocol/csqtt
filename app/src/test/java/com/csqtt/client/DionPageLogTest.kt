package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Test

/** The Dion sign-in page's script errors reach «Логи» with no e-mail or token in them (card p3-phone-fixes, the review's F4). */
class DionPageLogTest {
    @Test
    fun aScriptErrorLosesItsEmailAndToken() {
        assertEquals(
            "AxiosError: user <e-mail> refused, token <token>",
            DionPageLog.scrubbed("AxiosError: user ivan.petrov+vk@mail.example.ru refused, token eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.abc-DEF_1"),
        )
        assertEquals("Failed to load resource: 404", DionPageLog.scrubbed("Failed to load resource: 404"))
    }
}
