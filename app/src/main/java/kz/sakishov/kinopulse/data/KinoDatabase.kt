package kz.sakishov.kinopulse.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kz.sakishov.kinopulse.model.AccountRole
import kz.sakishov.kinopulse.model.KinoMovie
import kz.sakishov.kinopulse.model.KinoSession
import kz.sakishov.kinopulse.model.KinoUser
import kz.sakishov.kinopulse.model.RegistrationResult
import kz.sakishov.kinopulse.model.TicketType
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

class KinoDatabase(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE users (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                email TEXT NOT NULL COLLATE NOCASE UNIQUE,
                password_hash TEXT NOT NULL,
                password_salt TEXT NOT NULL,
                role TEXT NOT NULL CHECK(role IN ('VIEWER','STAFF')),
                created_at INTEGER NOT NULL,
                firebase_uid TEXT UNIQUE
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE movies (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                genre TEXT NOT NULL,
                duration_minutes INTEGER NOT NULL,
                age_rating TEXT NOT NULL,
                description TEXT NOT NULL,
                poster_color TEXT NOT NULL,
                poster_path TEXT NOT NULL,
                is_active INTEGER NOT NULL DEFAULT 1
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE sessions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                movie_id INTEGER NOT NULL REFERENCES movies(id) ON DELETE CASCADE,
                cinema TEXT NOT NULL,
                hall TEXT NOT NULL,
                starts_at INTEGER NOT NULL,
                price INTEGER NOT NULL CHECK(price >= 0),
                seat_count INTEGER NOT NULL DEFAULT 48 CHECK(seat_count > 0),
                is_active INTEGER NOT NULL DEFAULT 1,
                firebase_id TEXT
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE bookings (
                code TEXT PRIMARY KEY,
                user_id INTEGER NOT NULL REFERENCES users(id),
                session_id INTEGER NOT NULL REFERENCES sessions(id),
                seats TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                checked_in INTEGER NOT NULL DEFAULT 0,
                payment_method TEXT NOT NULL,
                payment_status TEXT NOT NULL,
                refunded_at INTEGER,
                ticket_type TEXT NOT NULL DEFAULT 'ADULT'
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX idx_sessions_movie_time ON sessions(movie_id, starts_at)")
        db.execSQL("CREATE UNIQUE INDEX idx_sessions_firebase_id ON sessions(firebase_id)")
        db.execSQL("CREATE INDEX idx_bookings_user ON bookings(user_id)")
        seedMovies(db)
        seedSessions(db)
        seedStaff(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE bookings ADD COLUMN payment_method TEXT NOT NULL DEFAULT 'Не указано'")
            db.execSQL("ALTER TABLE bookings ADD COLUMN payment_status TEXT NOT NULL DEFAULT 'Старая бронь'")
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE bookings ADD COLUMN refunded_at INTEGER")
        }
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE movies ADD COLUMN poster_path TEXT NOT NULL DEFAULT ''")
            updateMovieCatalog(db)
        }
        if (oldVersion < 5) db.execSQL("ALTER TABLE bookings ADD COLUMN ticket_type TEXT NOT NULL DEFAULT 'ADULT'")
        if (oldVersion < 6) db.execSQL("ALTER TABLE users ADD COLUMN firebase_uid TEXT")
        if (oldVersion < 7) {
            db.execSQL("ALTER TABLE sessions ADD COLUMN firebase_id TEXT")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_sessions_firebase_id ON sessions(firebase_id)")
        }
    }

    @Synchronized
    fun signIn(emailInput: String, password: String): KinoUser? {
        val email = emailInput.trim().lowercase(Locale.ROOT)
        if (email.isBlank() || password.isEmpty()) return null
        readableDatabase.rawQuery(
            "SELECT id,name,email,password_hash,password_salt,role,firebase_uid FROM users WHERE email = ? LIMIT 1",
            arrayOf(email)
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            val salt = cursor.getString(4)
            val expected = cursor.getString(3)
            if (!constantTimeEquals(expected, hashPassword(salt, password))) return null
            return KinoUser(cursor.getLong(0), cursor.getString(1), cursor.getString(2), AccountRole.valueOf(cursor.getString(5)), cursor.getString(6))
        }
    }

    @Synchronized
    fun registerViewer(nameInput: String, emailInput: String, password: String): RegistrationResult {
        val name = nameInput.trim().replace(Regex("\\s+"), " ")
        val email = emailInput.trim().lowercase(Locale.ROOT)
        if (name.length < 2) return RegistrationResult.Error("Введите имя минимум из двух символов")
        if (!EMAIL_REGEX.matches(email)) return RegistrationResult.Error("Проверьте адрес электронной почты")
        if (password.length < 8) return RegistrationResult.Error("Пароль должен содержать не менее 8 символов")

        val salt = UUID.randomUUID().toString()
        val values = ContentValues().apply {
            put("name", name)
            put("email", email)
            put("password_hash", hashPassword(salt, password))
            put("password_salt", salt)
            put("role", AccountRole.VIEWER.name)
            put("created_at", System.currentTimeMillis())
        }
        val id = writableDatabase.insertWithOnConflict("users", null, values, SQLiteDatabase.CONFLICT_IGNORE)
        if (id == -1L) return RegistrationResult.Error("Аккаунт с таким адресом уже существует")
        return RegistrationResult.Created(KinoUser(id, name, email, AccountRole.VIEWER))
    }

    fun userById(id: Long): KinoUser? = readableDatabase.rawQuery(
        "SELECT id,name,email,role,firebase_uid FROM users WHERE id = ? LIMIT 1", arrayOf(id.toString())
    ).use { cursor ->
        if (!cursor.moveToFirst()) null else KinoUser(
            cursor.getLong(0), cursor.getString(1), cursor.getString(2), AccountRole.valueOf(cursor.getString(3)), cursor.getString(4)
        )
    }

    fun userByFirebaseUid(uid: String): KinoUser? = readableDatabase.rawQuery(
        "SELECT id,name,email,role,firebase_uid FROM users WHERE firebase_uid=? LIMIT 1", arrayOf(uid)
    ).use { cursor ->
        if (!cursor.moveToFirst()) null else KinoUser(
            cursor.getLong(0), cursor.getString(1), cursor.getString(2), AccountRole.valueOf(cursor.getString(3)), cursor.getString(4)
        )
    }

    @Synchronized
    fun upsertFirebaseUser(uid: String, nameInput: String, emailInput: String, role: AccountRole): KinoUser? {
        val name = nameInput.trim().ifBlank { emailInput.substringBefore('@') }
        val email = emailInput.trim().lowercase(Locale.ROOT)
        if (uid.isBlank() || !EMAIL_REGEX.matches(email)) return null
        val db = writableDatabase
        val existingId = db.rawQuery(
            "SELECT id FROM users WHERE firebase_uid=? OR email=? LIMIT 1",
            arrayOf(uid, email)
        ).use { if (it.moveToFirst()) it.getLong(0) else null }
        val values = ContentValues().apply {
            put("name", name)
            put("email", email)
            put("role", role.name)
            put("firebase_uid", uid)
        }
        val id = if (existingId != null) {
            db.update("users", values, "id=?", arrayOf(existingId.toString()))
            existingId
        } else {
            values.put("password_hash", "")
            values.put("password_salt", "")
            values.put("created_at", System.currentTimeMillis())
            db.insert("users", null, values).takeIf { it != -1L } ?: return null
        }
        return KinoUser(id, name, email, role, uid)
    }

    @Synchronized
    fun upsertCloudSession(session: KinoSession): Boolean {
        if (movie(session.movieId) == null || session.id <= 0L || session.price < 0 || session.seatCount <= 0) return false
        val db = writableDatabase
        val values = ContentValues().apply {
            put("movie_id", session.movieId)
            put("cinema", session.cinema)
            put("hall", session.hall)
            put("starts_at", session.startsAt)
            put("price", session.price)
            put("seat_count", session.seatCount)
            put("is_active", 1)
            put("firebase_id", session.firebaseId)
        }
        val existingId = session.firebaseId?.let { cloudId ->
            db.rawQuery("SELECT id FROM sessions WHERE firebase_id=? LIMIT 1", arrayOf(cloudId)).use {
                if (it.moveToFirst()) it.getLong(0) else null
            }
        } ?: if (session.firebaseId?.startsWith("seed_") == true) session.id else null
        val updated = existingId?.let { db.update("sessions", values, "id=?", arrayOf(it.toString())) } ?: 0
        if (updated > 0) return true
        return db.insert("sessions", null, values) != -1L
    }

    fun sessionIdByFirebaseId(firebaseId: String): Long? = readableDatabase.rawQuery(
        "SELECT id FROM sessions WHERE firebase_id=? LIMIT 1", arrayOf(firebaseId)
    ).use { if (it.moveToFirst()) it.getLong(0) else null }

    @Synchronized
    fun linkSessionToFirebase(localSessionId: Long, firebaseId: String): Boolean = writableDatabase.update(
        "sessions", ContentValues().apply { put("firebase_id", firebaseId) },
        "id=?", arrayOf(localSessionId.toString())
    ) == 1

    @Synchronized
    fun upsertCloudBooking(
        code: String,
        userId: Long,
        sessionId: Long,
        seats: List<String>,
        createdAt: Long,
        checkedIn: Boolean,
        paymentMethod: String,
        paymentStatus: String,
        refundedAt: Long?,
        ticketType: TicketType
    ): Boolean {
        if (code.isBlank() || seats.isEmpty() || userById(userId) == null || session(sessionId) == null) return false
        val values = ContentValues().apply {
            put("user_id", userId)
            put("session_id", sessionId)
            put("seats", seats.joinToString(","))
            put("created_at", createdAt)
            put("checked_in", if (checkedIn) 1 else 0)
            put("payment_method", paymentMethod)
            put("payment_status", paymentStatus)
            if (refundedAt == null) putNull("refunded_at") else put("refunded_at", refundedAt)
            put("ticket_type", ticketType.name)
        }
        val db = writableDatabase
        val updated = db.update("bookings", values, "code=?", arrayOf(code))
        if (updated > 0) return true
        values.put("code", code)
        return db.insert("bookings", null, values) != -1L
    }

    fun movies(): List<KinoMovie> = readableDatabase.rawQuery(
        "SELECT id,title,genre,duration_minutes,age_rating,description,poster_color,poster_path FROM movies WHERE is_active=1 ORDER BY id",
        null
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(cursor.toMovie())
        }
    }

    fun movie(movieId: Long): KinoMovie? = readableDatabase.rawQuery(
        "SELECT id,title,genre,duration_minutes,age_rating,description,poster_color,poster_path FROM movies WHERE id=? AND is_active=1 LIMIT 1",
        arrayOf(movieId.toString())
    ).use { cursor -> if (cursor.moveToFirst()) cursor.toMovie() else null }

    fun sessions(movieId: Long? = null): List<KinoSession> {
        val sql = if (movieId == null) {
            "SELECT s.id,s.movie_id,m.title,s.cinema,s.hall,s.starts_at,s.price,s.seat_count,s.firebase_id FROM sessions s JOIN movies m ON m.id=s.movie_id WHERE s.is_active=1 ORDER BY s.starts_at"
        } else {
            "SELECT s.id,s.movie_id,m.title,s.cinema,s.hall,s.starts_at,s.price,s.seat_count,s.firebase_id FROM sessions s JOIN movies m ON m.id=s.movie_id WHERE s.is_active=1 AND s.movie_id=? ORDER BY s.starts_at"
        }
        val args = if (movieId == null) null else arrayOf(movieId.toString())
        return readableDatabase.rawQuery(sql, args).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.toSession())
            }
        }
    }

    fun session(sessionId: Long): KinoSession? = readableDatabase.rawQuery(
        "SELECT s.id,s.movie_id,m.title,s.cinema,s.hall,s.starts_at,s.price,s.seat_count,s.firebase_id FROM sessions s JOIN movies m ON m.id=s.movie_id WHERE s.id=? LIMIT 1",
        arrayOf(sessionId.toString())
    ).use { cursor -> if (cursor.moveToFirst()) cursor.toSession() else null }

    @Synchronized
    fun addSession(movieId: Long, cinema: String, hall: String, startsAt: Long, price: Int): Long? {
        if (movie(movieId) == null || cinema.isBlank() || hall.isBlank() || startsAt <= System.currentTimeMillis() || price < 0) return null
        val values = ContentValues().apply {
            put("movie_id", movieId)
            put("cinema", cinema.trim())
            put("hall", hall.trim())
            put("starts_at", startsAt)
            put("price", price)
            put("seat_count", 48)
            put("is_active", 1)
        }
        return writableDatabase.insert("sessions", null, values).takeIf { it != -1L }
    }

    fun sessionCount(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM sessions WHERE is_active=1", null).use {
        if (it.moveToFirst()) it.getInt(0) else 0
    }

    private fun seedMovies(db: SQLiteDatabase) {
        val items = listOf(
            SeedMovie("Интерстеллар", "Фантастика · Приключения", 169, "12+", "Команда исследователей отправляется через червоточину, чтобы найти человечеству новый дом.", "#49377A", "gEU2QniE6E77NI6lCU6MxlNBvIx.jpg"),
            SeedMovie("Матрица", "Фантастика · Боевик", 136, "16+", "Хакер Нео узнаёт, что привычный мир — искусственная реальность.", "#24564E", "f89U3ADr1oiB1s9GkdPOEpXUk5H.jpg"),
            SeedMovie("Крёстный отец", "Криминальная драма", 175, "18+", "Сага о семье Корлеоне и цене власти в послевоенной Америке.", "#754738", "3bhkrj58Vtu7enYsRolD1fZdja1.jpg"),
            SeedMovie("Криминальное чтиво", "Криминал · Драма", 154, "18+", "Переплетённые истории Лос-Анджелеса в культовом фильме Квентина Тарантино.", "#A34F48", "vQWk5YBFWF4bZaofAbv0tShwBvQ.jpg"),
            SeedMovie("Унесённые призраками", "Анимация · Фэнтези", 125, "6+", "Тихиро попадает в мир духов и ищет способ вернуть родителей.", "#397072", "39wmItIWsg5sZMyRUHLkWBcuVCM.jpg"),
            SeedMovie("Начало", "Фантастика · Триллер", 148, "16+", "Команда специалистов проникает в сны, чтобы выполнить невозможное задание.", "#34415B", "xlaY2zyzMfkhk0HSC5VUwzoZPU1.jpg")
        )
        items.forEach { movie ->
            db.insertOrThrow("movies", null, ContentValues().apply {
                put("title", movie.title)
                put("genre", movie.genre)
                put("duration_minutes", movie.duration)
                put("age_rating", movie.rating)
                put("description", movie.description)
                put("poster_color", movie.color)
                put("poster_path", movie.posterPath)
                put("is_active", 1)
            })
        }
    }

    private fun seedSessions(db: SQLiteDatabase) {
        val ids = mutableListOf<Long>()
        db.rawQuery("SELECT id FROM movies ORDER BY id", null).use { cursor ->
            while (cursor.moveToNext()) ids.add(cursor.getLong(0))
        }
        if (ids.isEmpty()) return
        val dayZero = calendarAt(18, 20).timeInMillis
        val dayZeroLate = calendarAt(21, 10).timeInMillis
        val tomorrow = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 1); set(Calendar.HOUR_OF_DAY, 16); set(Calendar.MINUTE, 40); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
        listOf(
            Triple(ids[0], "Kinopark Dostyk", "Зал 2"),
            Triple(ids[1], "Chaplin Mega", "Зал 4"),
            Triple(ids[2], "Kinopark Dostyk", "Зал 1"),
            Triple(ids[3], "Chaplin Mega", "Зал 3"),
            Triple(ids[4], "Kinopark Dostyk", "Зал 5"),
            Triple(ids[5], "Chaplin Mega", "Зал 1")
        ).forEachIndexed { index, item ->
            val startsAt = when (index % 3) { 0 -> dayZero; 1 -> dayZeroLate; else -> tomorrow }
            val values = ContentValues().apply {
                put("movie_id", item.first)
                put("cinema", item.second)
                put("hall", item.third)
                put("starts_at", startsAt + (index / 3) * 60L * 60L * 1000L)
                put("price", 1800 + (index % 3) * 400)
                put("seat_count", 48)
                put("is_active", 1)
            }
            db.insertOrThrow("sessions", null, values)
        }
    }

    private fun updateMovieCatalog(db: SQLiteDatabase) {
        val items = listOf(
            SeedMovie("Интерстеллар", "Фантастика · Приключения", 169, "12+", "Команда исследователей отправляется через червоточину, чтобы найти человечеству новый дом.", "#49377A", "gEU2QniE6E77NI6lCU6MxlNBvIx.jpg"),
            SeedMovie("Матрица", "Фантастика · Боевик", 136, "16+", "Хакер Нео узнаёт, что привычный мир — искусственная реальность.", "#24564E", "f89U3ADr1oiB1s9GkdPOEpXUk5H.jpg"),
            SeedMovie("Крёстный отец", "Криминальная драма", 175, "18+", "Сага о семье Корлеоне и цене власти в послевоенной Америке.", "#754738", "3bhkrj58Vtu7enYsRolD1fZdja1.jpg"),
            SeedMovie("Криминальное чтиво", "Криминал · Драма", 154, "18+", "Переплетённые истории Лос-Анджелеса в культовом фильме Квентина Тарантино.", "#A34F48", "vQWk5YBFWF4bZaofAbv0tShwBvQ.jpg"),
            SeedMovie("Унесённые призраками", "Анимация · Фэнтези", 125, "6+", "Тихиро попадает в мир духов и ищет способ вернуть родителей.", "#397072", "39wmItIWsg5sZMyRUHLkWBcuVCM.jpg"),
            SeedMovie("Начало", "Фантастика · Триллер", 148, "16+", "Команда специалистов проникает в сны, чтобы выполнить невозможное задание.", "#34415B", "xlaY2zyzMfkhk0HSC5VUwzoZPU1.jpg")
        )
        items.forEachIndexed { index, movie ->
            val values = ContentValues().apply {
                put("title", movie.title)
                put("genre", movie.genre)
                put("duration_minutes", movie.duration)
                put("age_rating", movie.rating)
                put("description", movie.description)
                put("poster_color", movie.color)
                put("poster_path", movie.posterPath)
            }
            db.update("movies", values, "id=?", arrayOf((index + 1).toString()))
        }
    }

    private fun seedStaff(db: SQLiteDatabase) {
        val salt = "kinopulse-demo-staff-v1"
        db.insertOrThrow("users", null, ContentValues().apply {
            put("name", "Тестовый сотрудник")
            put("email", DEMO_STAFF_EMAIL)
            put("password_hash", hashPassword(salt, DEMO_STAFF_PASSWORD))
            put("password_salt", salt)
            put("role", AccountRole.STAFF.name)
            put("created_at", System.currentTimeMillis())
        })
    }

    private fun calendarAt(hour: Int, minute: Int): Calendar = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, minute)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
        if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
    }

    private fun android.database.Cursor.toMovie() = KinoMovie(
        getLong(0), getString(1), getString(2), getInt(3), getString(4), getString(5), android.graphics.Color.parseColor(getString(6)), getString(7)
    )

    private fun android.database.Cursor.toSession() = KinoSession(
        getLong(0), getLong(1), getString(2), getString(3), getString(4), getLong(5), getInt(6), getInt(7),
        if (isNull(8)) null else getString(8)
    )

    companion object {
        const val DEMO_STAFF_EMAIL = "staff@kinopulse.demo"
        const val DEMO_STAFF_PASSWORD = "Kino2026!"
        const val DB_FILE_NAME = "kinopulse.db"
        const val METHOD_KASPI_DEMO = "Kaspi QR · демо"
        const val METHOD_CARD_DEMO = "Банковская карта · демо"
        private const val DB_NAME = DB_FILE_NAME
        private const val DB_VERSION = 7
        private val EMAIL_REGEX = Regex("^[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}$", RegexOption.IGNORE_CASE)

        fun formatSessionTime(epochMillis: Long): String = SimpleDateFormat("EEE, d MMM · HH:mm", Locale("ru")).format(Date(epochMillis))
        fun formatDate(epochMillis: Long): String = SimpleDateFormat("d MMMM yyyy, HH:mm", Locale("ru")).format(Date(epochMillis))
        fun hashPassword(salt: String, password: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest("$salt:$password".toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(Locale.ROOT, it) }
        }

        private fun constantTimeEquals(first: String, second: String): Boolean =
            MessageDigest.isEqual(first.toByteArray(Charsets.US_ASCII), second.toByteArray(Charsets.US_ASCII))
    }
}

private data class SeedMovie(
    val title: String,
    val genre: String,
    val duration: Int,
    val rating: String,
    val description: String,
    val color: String,
    val posterPath: String
)
