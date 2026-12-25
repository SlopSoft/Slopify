package slopsoft.slopify

internal fun nextRating(
    current: Boolean?,
    liked: Boolean,
): Boolean? = liked.takeUnless { it == current }
