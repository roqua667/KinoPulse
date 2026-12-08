package kz.sakishov.kinopulse.domain

import kz.sakishov.kinopulse.model.RefundCandidate

/** Persistence operations needed by the refund policy. */
interface RefundRepository {
    fun findRefundCandidate(viewerId: Long, bookingCode: String): RefundCandidate?
    fun markRefunded(viewerId: Long, bookingCode: String, refundedAt: Long): Boolean
}
