package xyz.chouxuewei.mobile_agent.chat

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class StableListFlowTest {
    private data class Row(val id: String, val text: String)

    @Test fun `unchanged rows keep their instance while the streaming row is replaced`() = runBlocking {
        val source = MutableSharedFlow<List<Row>>(replay = 1)
        val output = source.reuseUnchanged(Row::id).produceIn(this)

        source.emit(listOf(Row("a", "done"), Row("b", "he")))
        val first = output.receive()
        source.emit(listOf(Row("a", "done"), Row("b", "hello"), Row("c", "new")))
        val second = output.receive()

        assertEquals(listOf(Row("a", "done"), Row("b", "hello"), Row("c", "new")), second)
        assertSame(first[0], second[0])
        assertNotSame(first[1], second[1])
        output.cancel()
    }

    @Test fun `rows are decoded off the collecting thread`() = runBlocking {
        val collector = Thread.currentThread()
        var decoder: Thread? = null
        val source = MutableSharedFlow<List<Row>>(replay = 1).also { it.emit(listOf(Row("a", "x"))) }
        source.onEach { decoder = Thread.currentThread() }.reuseUnchanged(Row::id).first()
        assertNotSame(collector, decoder)
    }
}
