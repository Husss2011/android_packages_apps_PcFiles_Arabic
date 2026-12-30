package org.lineageos.pcfiles.core.android.annotation

/**
 * Tells R8 to keep a class and all its members. The platform's default rules (build/make/core/proguard.flags) keep
 * anything annotated with an annotation named `**android**.annotation*.Keep`; this package matches that pattern, so
 * core/, which has no androidx dependency, needs no flags file of its own. Use it for code reached only by
 * reflection.
 */
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS)
annotation class Keep
