package kz.sakishov.kinopulse.data

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.google.firebase.messaging.FirebaseMessaging
import kz.sakishov.kinopulse.model.AccountRole
import kz.sakishov.kinopulse.model.KinoSession
import kz.sakishov.kinopulse.model.KinoUser
import kz.sakishov.kinopulse.model.TicketPaymentStatus
import kz.sakishov.kinopulse.model.TicketType
import java.util.Locale
import java.util.UUID

/** Firebase Auth + Cloud Firestore + FCM boundary. SQLite remains the offline cache. */
class FirebaseGateway(context: Context, private val database: KinoDatabase) {
    private val app = try {
        FirebaseApp.getApps(context).firstOrNull() ?: FirebaseApp.initializeApp(context)
    } catch (_: Exception) {
        null
    }
    private val auth: FirebaseAuth? = app?.let { FirebaseAuth.getInstance(it) }
    private val store: FirebaseFirestore? = app?.let { FirebaseFirestore.getInstance(it) }
    val isConfigured: Boolean get() = auth != null && store != null

    fun signIn(email: String, password: String, callback: (Result<KinoUser>) -> Unit) {
        val firebaseAuth = auth ?: return callback(Result.failure(IllegalStateException("Firebase не настроен")))
        firebaseAuth.signInWithEmailAndPassword(email.trim(), password)
            .addOnSuccessListener { result ->
                val user = result.user ?: return@addOnSuccessListener callback(Result.failure(IllegalStateException("Профиль Firebase не найден")))
                loadOrCreateProfile(user, null, callback)
            }
            .addOnFailureListener { callback(Result.failure(it)) }
    }

    fun register(name: String, email: String, password: String, callback: (Result<KinoUser>) -> Unit) {
        val cleanName = name.trim().replace(Regex("\\s+"), " ")
        val cleanEmail = email.trim().lowercase(Locale.ROOT)
        when {
            cleanName.length < 2 -> return callback(Result.failure(IllegalArgumentException("Введите имя минимум из двух символов")))
            !EMAIL_REGEX.matches(cleanEmail) -> return callback(Result.failure(IllegalArgumentException("Проверьте адрес электронной почты")))
            password.length < 8 -> return callback(Result.failure(IllegalArgumentException("Пароль должен содержать не менее 8 символов")))
        }
        val firebaseAuth = auth ?: return callback(Result.failure(IllegalStateException("Firebase не настроен")))
        firebaseAuth.createUserWithEmailAndPassword(cleanEmail, password)
            .addOnSuccessListener { result ->
                val user = result.user ?: return@addOnSuccessListener callback(Result.failure(IllegalStateException("Не удалось создать профиль Firebase")))
                writeProfile(user, cleanName, AccountRole.VIEWER, callback)
            }
            .addOnFailureListener { callback(Result.failure(it)) }
    }

    private fun loadOrCreateProfile(user: FirebaseUser, preferredName: String?, callback: (Result<KinoUser>) -> Unit) {
        val firestore = store ?: return callback(Result.failure(IllegalStateException("Firestore недоступен")))
        firestore.collection(USERS).document(user.uid).get()
            .addOnSuccessListener { snapshot ->
                val role = roleFrom(snapshot.getString("role"))
                val name = preferredName ?: snapshot.getString("name") ?: user.displayName ?: user.email?.substringBefore('@') ?: "Зритель"
                if (snapshot.exists()) {
                    saveLocalUser(user, name, role, callback)
                } else {
                    writeProfile(user, name, AccountRole.VIEWER, callback)
                }
            }
            .addOnFailureListener { callback(Result.failure(it)) }
    }

    private fun writeProfile(user: FirebaseUser, name: String, role: AccountRole, callback: (Result<KinoUser>) -> Unit) {
        val email = user.email ?: return callback(Result.failure(IllegalStateException("В аккаунте не задан email")))
        val profile = mapOf(
            "uid" to user.uid,
            "name" to name,
            "email" to email.lowercase(Locale.ROOT),
            "role" to role.name,
            "createdAt" to System.currentTimeMillis()
        )
        val firestore = store ?: return callback(Result.failure(IllegalStateException("Firestore недоступен")))
        firestore.collection(USERS).document(user.uid).set(profile, SetOptions.merge())
            .addOnSuccessListener { saveLocalUser(user, name, role, callback) }
            .addOnFailureListener { callback(Result.failure(it)) }
    }

    private fun saveLocalUser(user: FirebaseUser, name: String, role: AccountRole, callback: (Result<KinoUser>) -> Unit) {
        val email = user.email ?: return callback(Result.failure(IllegalStateException("В аккаунте не задан email")))
        val local = database.upsertFirebaseUser(user.uid, name, email, role)
            ?: return callback(Result.failure(IllegalStateException("Не удалось сохранить профиль на устройстве")))
        callback(Result.success(local))
    }

    fun syncSessions(isStaff: Boolean, callback: (Result<Int>) -> Unit) {
        val firestore = store ?: return callback(Result.success(0))
        val sessions = database.sessions()
        val collection = firestore.collection(SESSIONS)
        collection.get()
            .addOnSuccessListener { existing ->
                val known = existing.documents.mapTo(mutableSetOf()) { it.id }
                val pending = mutableListOf<Pair<KinoSession, String>>()
                if (isStaff) {
                    sessions.filter { it.id in 1L..6L }.forEach { session ->
                        val documentId = "seed_${session.id}"
                        if (documentId !in known) pending += session to documentId
                    }
                    sessions.filter { it.id > 6L && it.firebaseId == null }.forEach { session ->
                        pending += session to "session_${UUID.randomUUID()}"
                    }
                }
                val batch = firestore.batch()
                pending.forEach { (session, documentId) ->
                    batch.set(collection.document(documentId), session.toCloudMap())
                }
                batch.commit().addOnSuccessListener {
                    pending.filter { it.first.id > 6L }.forEach { (session, documentId) ->
                        database.linkSessionToFirebase(session.id, documentId)
                    }
                    collection.get()
                        .addOnSuccessListener { snapshot ->
                            var count = 0
                            snapshot.documents.forEach { document ->
                                val remote = document.toSession() ?: return@forEach
                                if (database.upsertCloudSession(remote)) count++
                            }
                            callback(Result.success(count))
                        }
                        .addOnFailureListener { callback(Result.failure(it)) }
                }.addOnFailureListener { callback(Result.failure(it)) }
            }
            .addOnFailureListener { callback(Result.failure(it)) }
    }

    fun publishSession(session: KinoSession, callback: (Result<Unit>) -> Unit) {
        val firestore = store ?: return callback(Result.failure(IllegalStateException("Firebase не настроен")))
        val id = session.firebaseId ?: "session_${UUID.randomUUID()}"
        firestore.collection(SESSIONS).document(id).set(session.toCloudMap())
            .addOnSuccessListener {
                database.linkSessionToFirebase(session.id, id)
                callback(Result.success(Unit))
            }
            .addOnFailureListener { callback(Result.failure(it)) }
    }

    fun fetchReservedSeats(session: KinoSession, callback: (Result<Set<String>>) -> Unit) {
        val firestore = store ?: return callback(Result.success(emptySet()))
        val firebaseId = session.firebaseId ?: return callback(Result.success(emptySet()))
        firestore.collection(SESSIONS).document(firebaseId).collection(RESERVATIONS).get()
            .addOnSuccessListener { snapshot -> callback(Result.success(snapshot.documents.mapTo(mutableSetOf()) { it.id })) }
            .addOnFailureListener { callback(Result.failure(it)) }
    }

    fun refreshMessagingToken() {
        val uid = auth?.currentUser?.uid ?: return
        FirebaseMessaging.getInstance().token.addOnSuccessListener { token ->
            store?.collection(USERS)?.document(uid)?.update("fcmTokens", com.google.firebase.firestore.FieldValue.arrayUnion(token))
        }
    }

    fun createBooking(
        user: KinoUser,
        session: KinoSession,
        seats: List<String>,
        ticketType: TicketType,
        paymentMethod: String,
        callback: (Result<String>) -> Unit
    ) {
        val firestore = store ?: return callback(Result.failure(IllegalStateException("Firebase не настроен")))
        val uid = auth?.currentUser?.uid ?: return callback(Result.failure(IllegalStateException("Войдите в аккаунт Firebase")))
        if (user.firebaseUid != uid) return callback(Result.failure(IllegalStateException("Firebase-сессия не совпадает с пользователем приложения. Войдите снова")))
        val sessionId = session.firebaseId ?: return callback(Result.failure(IllegalStateException("Сначала синхронизируйте сеансы с Firebase")))
        val normalizedSeats = seats.map { it.trim().uppercase(Locale.ROOT) }.distinct().sorted()
        if (normalizedSeats.isEmpty()) return callback(Result.failure(IllegalArgumentException("Выберите хотя бы одно место")))
        val seatPattern = Regex("([A-H])([1-6])")
        val seatsValid = normalizedSeats.all { seat ->
            val match = seatPattern.matchEntire(seat) ?: return@all false
            val row = match.groupValues[1].first() - 'A'
            val column = match.groupValues[2].toInt()
            row * SEATS_PER_ROW + column <= session.seatCount
        }
        if (!seatsValid) return callback(Result.failure(IllegalArgumentException("Некорректный номер места")))
        val code = "KP-${UUID.randomUUID().toString().take(8).uppercase(Locale.ROOT)}"
        val sessionRef = firestore.collection(SESSIONS).document(sessionId)
        val bookingRef = firestore.collection(BOOKINGS).document(code)
        firestore.runTransaction { transaction ->
            val remoteSession = transaction.get(sessionRef)
            if (!remoteSession.exists()) return@runTransaction CloudOutcome.Error("Сеанс не найден в облачной базе")
            val reservationRefs = normalizedSeats.map { seat -> sessionRef.collection(RESERVATIONS).document(seat) }
            val reservationSnapshots = reservationRefs.map { reference -> transaction.get(reference) }
            if (reservationSnapshots.any { it.exists() }) return@runTransaction CloudOutcome.Error("Одно из мест уже забронировано. Обновите список мест")
            val start = remoteSession.getLong("startsAt") ?: 0L
            if (start <= System.currentTimeMillis()) return@runTransaction CloudOutcome.Error("Сеанс уже начался")
            val price = (remoteSession.getLong("price") ?: session.price.toLong()).toInt()
            val total = ticketType.priceFor(price) * normalizedSeats.size
            val now = System.currentTimeMillis()
            transaction.set(bookingRef, mapOf(
                "code" to code,
                "viewerUid" to uid,
                "viewerName" to user.name,
                "viewerEmail" to user.email,
                "sessionId" to sessionId,
                "seats" to normalizedSeats,
                "createdAt" to now,
                "checkedIn" to false,
                "paymentMethod" to paymentMethod,
                "paymentStatus" to TicketPaymentStatus.DEMO_PAID,
                "refundedAt" to null,
                "ticketType" to ticketType.name,
                "totalPrice" to total
            ))
            reservationRefs.forEachIndexed { index, reference ->
                transaction.set(reference, mapOf("bookingCode" to code, "viewerUid" to uid, "seat" to normalizedSeats[index]))
            }
            CloudOutcome.Success(code)
        }.addOnSuccessListener { outcome ->
            when (outcome) {
                is CloudOutcome.Success<*> -> callback(Result.success(outcome.value as String))
                is CloudOutcome.Error -> callback(Result.failure(IllegalStateException(outcome.message)))
            }
        }.addOnFailureListener { callback(Result.failure(it)) }
    }

    fun syncBookings(isStaff: Boolean, callback: (Result<Int>) -> Unit) {
        val firestore = store ?: return callback(Result.success(0))
        val uid = auth?.currentUser?.uid ?: return callback(Result.success(0))
        val query = if (isStaff) firestore.collection(BOOKINGS).get()
        else firestore.collection(BOOKINGS).whereEqualTo("viewerUid", uid).get()
        query.addOnSuccessListener { snapshot ->
            var count = 0
            snapshot.documents.forEach { doc ->
                val code = doc.getString("code") ?: doc.id
                val viewerUid = doc.getString("viewerUid") ?: return@forEach
                val email = doc.getString("viewerEmail") ?: "$viewerUid@firebase.local"
                val name = doc.getString("viewerName") ?: email.substringBefore('@')
                val role = database.userByFirebaseUid(viewerUid)?.role ?: AccountRole.VIEWER
                val viewer = database.upsertFirebaseUser(viewerUid, name, email, role) ?: return@forEach
                val sessionFirebaseId = doc.getString("sessionId") ?: return@forEach
                val localSessionId = database.sessionIdByFirebaseId(sessionFirebaseId) ?: return@forEach
                val seats = (doc.get("seats") as? List<*>)?.mapNotNull { it as? String } ?: return@forEach
                val ticketType = TicketType.fromStoredValue(doc.getString("ticketType"))
                val okay = database.upsertCloudBooking(
                    code = code,
                    userId = viewer.id,
                    sessionId = localSessionId,
                    seats = seats,
                    createdAt = doc.getLong("createdAt") ?: System.currentTimeMillis(),
                    checkedIn = doc.getBoolean("checkedIn") ?: false,
                    paymentMethod = doc.getString("paymentMethod") ?: "Firebase",
                    paymentStatus = doc.getString("paymentStatus") ?: TicketPaymentStatus.DEMO_PAID,
                    refundedAt = doc.getLong("refundedAt"),
                    ticketType = ticketType
                )
                if (okay) count++
            }
            callback(Result.success(count))
        }.addOnFailureListener { callback(Result.failure(it)) }
    }

    fun markCheckedIn(code: String, callback: (Result<Unit>) -> Unit) {
        val firestore = store ?: return callback(Result.failure(IllegalStateException("Firebase не настроен")))
        val reference = firestore.collection(BOOKINGS).document(code)
        firestore.runTransaction { transaction ->
            val booking = transaction.get(reference)
            if (!booking.exists() || booking.getBoolean("checkedIn") == true ||
                booking.getString("paymentStatus") != TicketPaymentStatus.DEMO_PAID
            ) return@runTransaction CloudOutcome.Error("Билет не оплачен или уже проверен")
            transaction.update(reference, "checkedIn", true)
            CloudOutcome.Success(Unit)
        }.addOnSuccessListener { outcome -> outcome.toResult(callback) }
            .addOnFailureListener { callback(Result.failure(it)) }
    }

    fun refundBooking(code: String, callback: (Result<Int>) -> Unit) {
        val firestore = store ?: return callback(Result.failure(IllegalStateException("Firebase не настроен")))
        val uid = auth?.currentUser?.uid ?: return callback(Result.failure(IllegalStateException("Войдите в аккаунт Firebase")))
        val bookingRef = firestore.collection(BOOKINGS).document(code)
        firestore.runTransaction { transaction ->
            val booking = transaction.get(bookingRef)
            val sessionId = booking.getString("sessionId")
                ?: return@runTransaction CloudOutcome.Error("Бронь не найдена")
            val sessionRef = firestore.collection(SESSIONS).document(sessionId)
            val session = transaction.get(sessionRef)
            val ownerUid = booking.getString("viewerUid")
            if (ownerUid != uid) return@runTransaction CloudOutcome.Error("Можно вернуть только свой билет")
            if (booking.getBoolean("checkedIn") == true || booking.getString("paymentStatus") != TicketPaymentStatus.DEMO_PAID) {
                return@runTransaction CloudOutcome.Error("Этот билет нельзя вернуть")
            }
            val startsAt = session.getLong("startsAt") ?: 0L
            if (startsAt <= System.currentTimeMillis()) return@runTransaction CloudOutcome.Error("Возврат доступен до начала сеанса")
            val seats = (booking.get("seats") as? List<*>)?.mapNotNull { it as? String }.orEmpty()
            val reservationRefs = seats.map { sessionRef.collection(RESERVATIONS).document(it) }
            val reservations = reservationRefs.map { reference -> transaction.get(reference) }
            val amount = (booking.getLong("totalPrice") ?: 0L).toInt()
            transaction.update(bookingRef, mapOf(
                "paymentStatus" to TicketPaymentStatus.DEMO_REFUNDED,
                "refundedAt" to System.currentTimeMillis()
            ))
            reservations.forEachIndexed { index, reservation ->
                if (reservation.getString("bookingCode") == code) transaction.delete(reservationRefs[index])
            }
            CloudOutcome.Success(amount)
        }.addOnSuccessListener { outcome ->
            when (outcome) {
                is CloudOutcome.Success<*> -> callback(Result.success(outcome.value as Int))
                is CloudOutcome.Error -> callback(Result.failure(IllegalStateException(outcome.message)))
            }
        }.addOnFailureListener { callback(Result.failure(it)) }
    }

    fun signOut() {
        if (isConfigured) FirebaseMessaging.getInstance().unsubscribeFromTopic(UPDATES_TOPIC)
        auth?.signOut()
    }

    fun subscribeToCinemaUpdates() {
        if (isConfigured) FirebaseMessaging.getInstance().subscribeToTopic(UPDATES_TOPIC)
    }

    fun roleFor(uid: String, callback: (AccountRole) -> Unit) {
        val firestore = store ?: return callback(AccountRole.VIEWER)
        firestore.collection(USERS).document(uid).get()
            .addOnSuccessListener { callback(roleFrom(it.getString("role"))) }
            .addOnFailureListener { callback(AccountRole.VIEWER) }
    }

    private fun KinoSession.toCloudMap(): Map<String, Any> = mapOf(
        "localId" to id,
        "movieId" to movieId,
        "movieTitle" to movieTitle,
        "cinema" to cinema,
        "hall" to hall,
        "startsAt" to startsAt,
        "price" to price,
        "seatCount" to seatCount
    )

    private fun DocumentSnapshot.toSession(): KinoSession? {
        val localId = getLong("localId") ?: id.removePrefix("seed_").toLongOrNull() ?: return null
        val movieId = getLong("movieId") ?: return null
        val movie = database.movie(movieId) ?: return null
        return KinoSession(
            id = localId,
            movieId = movieId,
            movieTitle = getString("movieTitle") ?: movie.title,
            cinema = getString("cinema") ?: return null,
            hall = getString("hall") ?: return null,
            startsAt = getLong("startsAt") ?: return null,
            price = (getLong("price") ?: return null).toInt(),
            seatCount = (getLong("seatCount") ?: 48L).toInt(),
            firebaseId = id
        )
    }

    private fun roleFrom(value: String?): AccountRole =
        if (value == AccountRole.STAFF.name) AccountRole.STAFF else AccountRole.VIEWER

    private fun CloudOutcome.toResult(callback: (Result<Unit>) -> Unit) {
        when (this) {
            is CloudOutcome.Success<*> -> callback(Result.success(Unit))
            is CloudOutcome.Error -> callback(Result.failure(IllegalStateException(message)))
        }
    }

    private sealed class CloudOutcome {
        data class Success<T>(val value: T) : CloudOutcome()
        data class Error(val message: String) : CloudOutcome()
    }

    companion object {
        const val UPDATES_TOPIC = "kinopulse_updates"
        private const val USERS = "users"
        private const val SESSIONS = "sessions"
        private const val BOOKINGS = "bookings"
        private const val RESERVATIONS = "seatReservations"
        private const val SEATS_PER_ROW = 6
        private val EMAIL_REGEX = Regex("^[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}$", RegexOption.IGNORE_CASE)
    }
}
