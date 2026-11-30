package ai.moonshine.voice

/**
 * Kotlin port of `TranscriberOption.java`.
 *
 * A `name`/`value` option passed to the native model loaders. Field names
 * are identical to the Java original — the native code reads them by field.
 * The explicit no-arg constructor mirrors Java's implicit one, which the
 * JNI layer uses to instantiate this class.
 *
 * (The Java original also exposed `name()` / `value()` methods; in Kotlin
 * those are the property accessors `option.name` / `option.value`.)
 */
data class TranscriberOption(
    var name: String = "",
    var value: String = "",
) {
    constructor() : this("", "")
}
