package kotlinx.coroutines

/**
 * Test fixture: what R8 leaves of a kotlinx class in a release build — the package survives, the class
 * name does not. Used by ErrorClassPolicyTest / TelemetryErrorNameTest; not part of kotlinx.coroutines.
 */
internal class u7(message: String) : IllegalStateException(message)
