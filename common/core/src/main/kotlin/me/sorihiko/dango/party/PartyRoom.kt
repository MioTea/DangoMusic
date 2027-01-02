package me.sorihiko.dango.party

/** 同服房间列表里的公开摘要；不包含 req、成员 UID、封面 URL 或完整 state。 */
data class PartyRoomSummary(
    val code: String,
    val hostName: String,
    val members: Int,
    val track: String,
    val artists: String,
    val playing: Boolean,
    val memberControl: Boolean,
)

/** 旧版服务端不认识 listRooms 时返回 [Unsupported]，界面优雅退回手输房间码。 */
sealed class RoomListResult {
    class Ok(val rooms: List<PartyRoomSummary>) : RoomListResult()
    object Unsupported : RoomListResult()
    object Failed : RoomListResult()
}
