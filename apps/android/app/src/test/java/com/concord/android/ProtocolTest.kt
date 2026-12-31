package com.concord.android

import io.socket.client.Ack
import io.socket.client.Socket
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class ProtocolTest {
    @Test fun incomingLinks() {
        assertEquals("ABCD2345", inviteCode("$DEFAULT_HOST/abcd2345/?ref=chat"))
        assertEquals(Destination(DEFAULT_HOST, "ABCD2345"), destination("concord://abcd2345", "https://example.org"))
        for (bad in listOf("https://example.org/ABCD2345", "$DEFAULT_HOST/ABCD2345/x",
            "concord://user@ABCD2345", "concord://ABCD1234", "concord://ABCD2345:80")) {
            assertNull(inviteCode(bad))
        }
    }

    @Test fun codesAndInvites() {
        val target = Destination("https://example.org:8443", "ABCD2345")
        assertEquals(target, destination(" abcd-2345 ", target.server))
        assertEquals(target, destination("${target.server}/abcd2345?ref=web", DEFAULT_HOST))
        for (bad in listOf("ABCD1234", "http://example.org/ABCD2345", "https://example.org/x/ABCD2345", "ABCDE")) {
            assertTrue(runCatching { destination(bad, DEFAULT_HOST) }.isFailure)
        }
    }

    @Test fun messageUsesServerSequence() {
        val signal = Signaling(Api(DEFAULT_HOST))
        signal.sync(json("conversation" to "room", "nextClientSequence" to 8,
            "credentials" to json("participantToken" to "new")))
        val first = signal.message("olá")
        assertEquals("room", first.getString("conversation"))
        assertEquals(8L, first.getLong("clientSequence"))
        assertEquals(9L, signal.message("oi").getLong("clientSequence"))
        assertEquals("new", signal.api.token)
    }

    @Test fun desktopInterop() {
        val server = System.getenv("CONCORD_INTEROP")
        assumeNotNull(server)
        require(server.startsWith("http://127.0.0.1:"))
        runBlocking {
            val api = Api(server)
            api.join("ABCD2345", "Android")
            val signal = Signaling(api)
            val socket = signal.socket
            val replies = LinkedBlockingQueue<JSONObject>()
            val messages = LinkedBlockingQueue<JSONObject>()
            fun reply(): JSONObject {
                val result = checkNotNull(replies.poll(8, TimeUnit.SECONDS))
                assertTrue(result.optBoolean("ok"))
                return result.getJSONObject("value")
            }
            val ack = Ack { replies.add(it.first() as JSONObject) }
            try {
                socket.on("chat:message") { messages.add(it.first() as JSONObject) }
                socket.on(Socket.EVENT_CONNECT) { socket.emit("session:sync", signal.syncRequest(), ack) }
                socket.connect()
                val state = reply()
                signal.sync(state)
                assertEquals(setOf("Android", "Desktop"), state.getJSONObject("presence")
                    .getJSONArray("participants").objects().map { it.getString("name") }.toSet())
                socket.emit("voice:state", json("muted" to true))
                socket.emit("chat:send", signal.message("Olá do Android"), ack)
                assertEquals("Android", reply().getString("senderName"))
                assertEquals("Olá do Android", messages.poll(5, TimeUnit.SECONDS)?.getString("content"))
                assertEquals("Olá do desktop", messages.poll(5, TimeUnit.SECONDS)?.getString("content"))
            } finally {
                socket.disconnect()
                api.request("leave", json())
            }
        }
    }
}
