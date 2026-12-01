package okhttp3

/**
 * Test fixture: what R8 leaves of an okhttp3 exception in a release build — the package survives, the class
 * name does not. Used by ErrorClassPolicyTest / TelemetryErrorNameTest; not part of OkHttp.
 */
internal class y3(message: String) : java.io.IOException(message)
