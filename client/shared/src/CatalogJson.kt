package slopsoft.slopify

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

internal fun album(fields: JsonObject) =
    LibraryAlbum(
        fields.getValue("id").jsonPrimitive.long,
        fields.getValue("title").jsonPrimitive.content,
        fields.getValue("artist").jsonPrimitive.content,
        fields.getValue("release_year").jsonPrimitive.int,
        fields.getValue("has_cover").jsonPrimitive.boolean,
        fields["artists"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty().ifEmpty {
            listOf(fields.getValue("artist").jsonPrimitive.content)
        },
        fields["revision"]?.jsonPrimitive?.long ?: 0,
        fields["artist_photos"]?.jsonObject?.mapValues { it.value.jsonPrimitive.long }.orEmpty(),
        fields["guest_artists"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
    )

internal fun song(item: JsonObject) = Song(album(item.getValue("album").jsonObject), libraryTrack(item))

internal fun libraryTrack(track: JsonObject) =
    LibraryTrack(
        track.getValue("id").jsonPrimitive.long,
        track.getValue("title").jsonPrimitive.content,
        track.getValue("track_number").jsonPrimitive.int,
        track["providers"]
            ?.jsonArray
            ?.map { it.jsonPrimitive.content }
            ?.toSet()
            .orEmpty(),
        track["artists"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
    )
