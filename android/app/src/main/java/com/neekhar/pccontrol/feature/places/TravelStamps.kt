package com.neekhar.pccontrol.feature.places

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.neekhar.pccontrol.R

/** Each kind of ticket gets its own ink: teal trains, terracotta flights, ochre stays, sage buses. */
private fun stampColor(type: TicketType): Color = when (type) {
    TicketType.Train -> Color(0xFF3F7F86)
    TicketType.Flight -> Color(0xFFC4623F)
    TicketType.Stay -> Color(0xFFC98F2B)
    TicketType.Bus -> Color(0xFF6F9363)
    TicketType.Activity -> Color(0xFF4A5F86)
    TicketType.Other -> Color(0xFF9A7B5C)
}

/** The stamp's colour, a touch lighter on dark paper so it still reads. */
@Composable
internal fun stampTint(type: TicketType): Color {
    val base = stampColor(type)
    return if (Ink.luminance() > .5f) lerp(base, Color.White, .22f) else base
}

/** VectorDrawables generated from the web SVGs by android/icons/sync-stamps.py. */
@Composable
internal fun TravelGlyph(type: TicketType, modifier: Modifier = Modifier, size: Dp = 22.dp) {
    val image = when (type) {
        TicketType.Train -> R.drawable.ic_trip_stamp_train
        TicketType.Flight -> R.drawable.ic_trip_stamp_flight
        TicketType.Stay -> R.drawable.ic_trip_stamp_stay
        TicketType.Bus -> R.drawable.ic_trip_stamp_bus
        TicketType.Activity -> R.drawable.ic_trip_stamp_activity
        TicketType.Other -> R.drawable.ic_trip_stamp_other
    }
    Image(painterResource(image), null, modifier.size(size))
}

@Composable
internal fun TravelStamp(type: TicketType, modifier: Modifier = Modifier, size: Dp = 48.dp, tilt: Float = 0f) {
    Box(modifier.size(size).rotate(tilt), contentAlignment = Alignment.Center) {
        Image(painterResource(R.drawable.ic_trip_stamp_paper), null, Modifier.matchParentSize())
        TravelGlyph(type, size = size * (100f / 120f))
    }
}

/** Keep the tilt stable for a given ticket, within two degrees of upright. */
internal fun stampTilt(id: Long): Float = (kotlin.math.abs(id % 5) - 2).toFloat()
