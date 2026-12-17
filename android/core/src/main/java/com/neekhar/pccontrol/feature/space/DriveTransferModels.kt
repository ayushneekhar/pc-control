package com.neekhar.pccontrol.feature.space

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

val ACTIVE_JOB_STATUSES: Set<String> = setOf("queued", "copying", "verifying", "cleaning")

@Serializable
data class TransferJob(
    val id: String,
    val op: String,
    @SerialName("item_id") val itemId: String = "",
    val kind: String = "movie",
    val title: String = "",
    val subtitle: String? = null,
    @SerialName("rel_path") val relPath: String = "",
    @SerialName("size_bytes") val sizeBytes: Long = 0L,
    val status: String,
    @SerialName("bytes_done") val bytesDone: Long = 0L,
    @SerialName("bytes_total") val bytesTotal: Long = 0L,
    val pct: Double = 0.0,
    @SerialName("speed_bps") val speedBps: Long = 0L,
    @SerialName("eta_s") val etaS: Long? = null,
    val error: String? = null,
    val warnings: List<String> = emptyList(),
    @SerialName("created_at") val createdAt: Long = 0L,
    @SerialName("started_at") val startedAt: Long? = null,
    @SerialName("finished_at") val finishedAt: Long? = null,
) {
    val isOffload: Boolean get() = op == "offload"
    val isRestore: Boolean get() = op == "restore"
    val isActive: Boolean get() = status in ACTIVE_JOB_STATUSES
    val canCancel: Boolean get() = isActive && status != "cleaning"
}

@Serializable
data class SpaceJobEnqueueError(
    val id: String = "",
    val error: String = "",
)

@Serializable
data class SpaceJobEnqueueResponse(
    val ok: Boolean = true,
    val jobs: List<TransferJob> = emptyList(),
    val errors: List<SpaceJobEnqueueError> = emptyList(),
)

@Serializable
data class DriveRelPathRequest(
    @SerialName("rel_path") val relPath: String,
)

@Serializable
data class DriveRelPathItemsBody(
    val items: List<DriveRelPathRequest>,
)
