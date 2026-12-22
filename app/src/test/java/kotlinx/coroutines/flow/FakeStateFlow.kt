package kotlinx.coroutines.flow

internal class FakeStateFlow<T>(private val current: T) {
    fun getValue(): T = current
}
