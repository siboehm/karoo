package dev.karooride

/**
 * Can the Karoo switch itself off ([PowerOff])? Asked at the service's start, about hourly while awake and at each going
 * to sleep. One line when first known in a process and at each change: `hx poweroff plugin=ok|disabled`. `disabled`
 * means that the permission is missing: `./dev grant` gives it.
 */
class PowerOffWatch {
    private var said: String? = null
    fun seen(reading: String): String? = if (reading == said) null else { said = reading; "hx poweroff plugin=$reading" }
    companion object { const val EVERY_TICKS = 3600 }
}
