package xyz.chouxuewei.mobile_agent.chat

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/**
 * Room 在流式回复的每次写库后都会重发整段会话，且每行都是新对象。
 * 这里把解码移出主线程，并沿用内容未变的旧实例：记录类型来自非 Compose 模块，
 * Compose 只按引用判断是否可跳过，沿用实例后才只重组正在生成的那一行。
 */
internal fun <T : Any, K> Flow<List<T>>.reuseUnchanged(key: (T) -> K): Flow<List<T>> = flow {
    var previous = emptyMap<K, T>()
    collect { values ->
        val reused = values.map { value -> previous[key(value)]?.takeIf { it == value } ?: value }
        previous = reused.associateBy(key)
        emit(reused)
    }
}.flowOn(Dispatchers.Default).conflate()
