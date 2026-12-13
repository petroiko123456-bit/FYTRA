package com.fytra.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.getcapacitor.JSObject
import com.getcapacitor.JSArray
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.getcapacitor.annotation.Permission
import com.getcapacitor.annotation.PermissionCallback
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

@CapacitorPlugin(
    name = "FytraStepCounter",
    permissions = [
        Permission(strings = [Manifest.permission.ACTIVITY_RECOGNITION], alias = "activity"),
        // ΝΕΟ: ξεχωριστό permission alias για τη μόνιμη ειδοποίηση του Foreground Service (Android 13+).
        // Raw string (όχι Manifest.permission.POST_NOTIFICATIONS) ώστε να μη χρειάζεται compileSdk 33+.
        Permission(strings = ["android.permission.POST_NOTIFICATIONS"], alias = "notifications")
    ]
)
class FytraStepCounterPlugin : Plugin(), SensorEventListener {

    companion object {
        const val TAG = "FytraDebug"

        // ΔΙΟΡΘΩΣΗ ΚΡΙΣΙΜΟΥ BUG (πολλαπλά, παράλληλα "αντίγραφα" του αλγορίθμου μέτρησης): επειδή το
        // Foreground Service κρατάει τη διεργασία ζωντανή ΑΚΟΜΑ ΚΙ ΟΤΑΝ η Activity/WebView καταστρέφεται
        // και ξαναδημιουργείται (κάθε νέο άνοιγμα της εφαρμογής), κάθε τέτοιο άνοιγμα δημιουργούσε ΝΕΟ
        // αντικείμενο αυτού του plugin -> ΝΕΕΣ registerListener() κλήσεις -> ΧΩΡΙΣ ΠΟΤΕ να απεγγράφεται
        // το ΠΡΟΗΓΟΥΜΕΝΟ, "ορφανό" αντικείμενο (αφού κανείς δεν καλεί ποτέ stop() ανάμεσα σε ανοίγματα).
        // Αποτέλεσμα: πολλαπλά, ανεξάρτητα, παράλληλα αντίγραφα του God Mode/v1/v2 filter έτρεχαν
        // ΤΑΥΤΟΧΡΟΝΑ, επεξεργαζόμενα τα ΙΔΙΑ δεδομένα αισθητήρα το καθένα ξεχωριστά — πιθανή αιτία
        // ασυνεπούς/διπλής πίστωσης βημάτων. Αυτή η στατική αναφορά κρατάει ΠΟΙΟ είναι το τρέχον, μοναδικό
        // "ενεργό" αντίγραφο σε όλη τη διεργασία· το start() (βλ. παρακάτω) την χρησιμοποιεί για να
        // απεγγράψει ΠΛΗΡΩΣ οποιοδήποτε προηγούμενο αντίγραφο πριν ξεκινήσει το δικό του.
        @Volatile private var activeInstance: FytraStepCounterPlugin? = null

        // ΝΕΟ (Σενάριο Β — καταγραφή βημάτων όσο η εφαρμογή είναι ΕΝΤΕΛΩΣ κλειστή):
        // SharedPreferences keys, εντελώς ξεχωριστά/ανεξάρτητα από το God Mode/v1/v2 filter.
        const val CLOSED_APP_PREFS_NAME = "FytraStepPrefs"
        const val KEY_LAST_RAW_STEP_COUNTER = "lastRawStepCounterValue"
        // ΝΕΟ (διόρθωση bug, ζητήθηκε ρητά — "βήματα από πριν τα μεσάνυχτα πιστώνονται στη λάθος μέρα"):
        // μαζί με την τιμή του μετρητή, αποθηκεύουμε ΚΑΙ ΠΟΤΕ ακριβώς καταγράφηκε (timestamp σε ms) — ώστε
        // το JS, όταν ανακτά ένα delta από το checkClosedAppSteps() παρακάτω, να μπορεί να ξέρει αν αυτό το
        // "παγωμένο" σημείο εκκίνησης ήταν ΗΔΗ από προηγούμενη ημέρα (π.χ. χθες το βράδυ πριν κλείσει η
        // εφαρμογή) και να πιστώσει τα ανακτημένα βήματα ΕΚΕΙ αντί να τα βάλει αυτόματα όλα στη "σημερινή"
        // μέρα. ΔΕΝ αγγίζει καθόλου το ίδιο το God Mode/v1/v2 filter — μόνο αυτό το ήδη απομονωμένο,
        // διαγνωστικό side-channel (TYPE_STEP_COUNTER) που υπήρχε ήδη.
        const val KEY_LAST_RAW_STEP_COUNTER_TS = "lastRawStepCounterTs"
        // ΝΕΟ: ΔΕΥΤΕΡΟΣ, ΑΝΕΞΑΡΤΗΤΟΣ μηχανισμός ασφαλείας — καλύπτει μια εντελώς διαφορετική περίπτωση
        // απώλειας βημάτων από το checkClosedAppSteps() παραπάνω (εκείνο βασίζεται στον hardware Android
        // step counter· αυτό εδώ βασίζεται στο ΔΙΚΟ ΜΑΣ God Mode/v1). Επειδή το Foreground Service κρατάει
        // τη διεργασία (και άρα το God Mode) ζωντανή ΑΚΟΜΑ ΚΙ ΑΦΟΥ καταστραφεί το JS/WebView (π.χ. μετά από
        // "κλείσιμο όλων των καρτελών"), το God Mode μπορεί να πιστώσει ένα πραγματικό βήμα ΤΗ ΣΤΙΓΜΗ που
        // δεν υπάρχει ΚΑΝΕΝΑΣ ζωντανός JS listener να το ακούσει — το notifyListeners() πάει στο κενό και
        // το βήμα χάνεται ΜΟΝΙΜΑ, χωρίς κανένα σφάλμα. Αυτό το κλειδί μετράει ΚΑΘΕ πίστωση βήματος σε
        // μόνιμη μνήμη· το JS "επιβεβαιώνει" την παραλαβή κάθε ζωντανού event (μηδενίζοντας το μετρητή) —
        // αν κάτι πιστωθεί ενώ δεν υπάρχει ζωντανό JS να επιβεβαιώσει, ο μετρητής ΣΥΣΣΩΡΕΥΕΤΑΙ, και το JS
        // το ανακτά ολόκληρο στο επόμενο άνοιγμα.
        const val KEY_PENDING_UNACKED_STEPS = "pendingUnackedSteps"

        // ΝΕΟ (ΔΙΟΡΘΩΣΗ ΠΡΑΓΜΑΤΙΚΟΥ BUG — "χάνονται τα βήματα μετά από κλείσιμο/restart", βλ. πλήρες
        // σχόλιο στο saveDailyBaselineNative παρακάτω): δύο νέα κλειδιά στο ΙΔΙΟ, ήδη αποδεδειγμένα
        // αξιόπιστο SharedPreferences αρχείο, + ένα lock για ασφαλή ταυτόχρονη πρόσβαση.
        const val KEY_DAILY_BASELINE_DAYKEY = "dailyBaselineDayKey"
        const val KEY_DAILY_BASELINE_STEPS = "dailyBaselineSteps"
        val DAILY_BASELINE_LOCK = Any()

        // ============================================================================
        // ΝΕΟ (Σενάριο Γ — ζητήθηκε ρητά: "να μοιράζει αυτόματα τα βήματα στις σωστές μέρες, ακόμα κι αν
        // ήταν κλειστό το κινητό ΠΟΛΛΕΣ μέρες και χωρίς wifi"). Το checkClosedAppSteps() παραπάνω δίνει
        // ΜΟΝΟ ΕΝΑ συνολικό άθροισμα + ΜΙΑ χρονοσφραγίδα -> αδύνατο να μοιραστεί σωστά σε πολλές
        // διαφορετικές ημέρες όταν η εφαρμογή ήταν κλειστή για παραπάνω από ένα μεσάνυχτο. Η λύση: ένα
        // ΕΝΤΕΛΩΣ ξεχωριστό, περιοδικό "στιγμιότυπο" του ΙΔΙΟΥ hardware μετρητή (TYPE_STEP_COUNTER) ΚΑΘΕ
        // μεσάνυχτο, μέσω AlarmManager (βλ. FytraMidnightSnapshotReceiver.kt) -> δουλεύει ΑΚΟΜΑ ΚΙ ΑΝ η
        // εφαρμογή είναι ΕΝΤΕΛΩΣ κλειστή (καμία διεργασία/JS/WebView ζωντανή), αρκεί η συσκευή να έχει
        // μπαταρία — καθαρά τοπικό (SharedPreferences), ΔΕΝ απαιτεί internet/wifi. ΔΕΝ αγγίζει καθόλου το
        // God Mode/v1/v2 filter -> μόνο αυτό το ήδη απομονωμένο, διαγνωστικό side-channel.
        // ============================================================================
        const val DAILY_SNAPSHOT_PREFS_NAME = "FytraStepPrefs" // ίδιο αρχείο preferences με το Σενάριο Β -> απλή συνέπεια, όχι απαραίτητο να είναι διαφορετικό
        const val DAILY_SNAPSHOT_KEY_PREFIX = "daySnapshotRaw_" // + "yyyy-MM-dd" -> Float: τιμή του μετρητή ΣΤΟ ΤΕΛΟΣ αυτής της ημέρας (δηλ. ακριβώς πριν ξεκινήσει η επόμενη)
        const val ACTION_MIDNIGHT_SNAPSHOT = "com.fytra.app.ACTION_MIDNIGHT_SNAPSHOT"
        const val MIDNIGHT_ALARM_REQUEST_CODE = 78341

        // Προγραμματίζει (ή ξαναπρογραμματίζει) το ΕΠΟΜΕΝΟ μεσάνυχτο alarm. Ασφαλές/idempotent να
        // καλείται επανειλημμένα (π.χ. σε κάθε άνοιγμα της εφαρμογής, ή μετά από κάθε πυροδότηση) -> το
        // AlarmManager απλά αντικαθιστά το προηγούμενο alarm με τον ΙΔΙΟ requestCode, δεν δημιουργούνται
        // "διπλά" alarms. Χρησιμοποιεί setAndAllowWhileIdle (ΟΧΙ setExactAndAllowWhileIdle) -> ΔΕΝ απαιτεί
        // το ειδικό permission SCHEDULE_EXACT_ALARM (Android 12+), με το κόστος ότι το Android μπορεί να
        // το πυροδοτήσει με κάποια καθυστέρηση (τυπικά λεπτά, σε βαθύ Doze ενδεχομένως περισσότερο) αντί
        // ακριβώς στις 00:00 — αποδεκτό εδώ, αφού ο σκοπός είναι να ξέρουμε "ΠΟΙΑ ΗΜΕΡΑ έληξε", όχι το
        // ακριβές δευτερόλεπτο.
        // ==========================================================================================
        // ΝΕΟ (ζητήθηκε ρητά): ΩΡΙΑΙΑ δειγματοληψία του hardware μετρητή βημάτων του κινητού, ΑΝΕΞΑΡΤΗΤΑ από
        // το God Mode/v1/v2 και από το μεσονύκτιο alarm. Κάθε ώρα (ακόμα κι αν η εφαρμογή είναι κλειστή)
        // αποθηκεύεται ένα ζεύγος (ώρα, τιμή μετρητή). Όταν λείπει το μεσονύκτιο "στιγμιότυπο" μιας μέρας,
        // η τιμή στα μεσάνυχτα υπολογίζεται από τα δύο γειτονικά δείγματα (το πολύ λίγα βήματα σφάλμα) και
        // δίνεται στο JS ΩΣ στιγμιότυπο — ΧΩΡΙΣ καμία αλλαγή στο JS. Καθαρά ανάγνωση/αποθήκευση: δεν
        // εγγράφεται καμία τιμή στα KEY_LAST_RAW_* και δεν αγγίζεται κανένας αλγόριθμος μέτρησης.
        // ==========================================================================================
        const val ACTION_HOURLY_SAMPLE = "com.fytra.app.ACTION_HOURLY_SAMPLE"
        const val HOURLY_ALARM_REQUEST_CODE = 78342
        const val KEY_HOURLY_SAMPLES = "hourlySamples" // "ts:value;ts:value;..." (ts σε ms)
        // ΝΕΟ (ζητήθηκε ρητά — "μικρύνουμε το παράθυρο απώλειας σε reboot/κλειστές περιόδους"): το διάστημα
        // δειγματοληψίας μειώθηκε από 60' σε 15' (βλ. scheduleHourlySampleAlarm παρακάτω) -> ~4x περισσότερα
        // δείγματα/μέρα, άρα το όριο ανέβηκε αναλογικά (1600 / 96 ανά μέρα ≈ 16.6 μέρες, ίδια συνολική
        // κάλυψη με πριν). ΔΕΝ αλλάζει τίποτα στο God Mode — καθαρά συχνότητα ανεξάρτητου side-channel.
        const val HOURLY_MAX_SAMPLES = 1600             // ~16-17 μέρες στα 15'

        fun scheduleHourlySampleAlarm(context: android.content.Context) {
            try {
                // ΝΕΟ: από ωριαίο (60') σε κάθε 15' -> σε περίπτωση reboot/Doze ανάμεσα σε δύο δείγματα,
                // χάνεται πολύ μικρότερο κομμάτι βημάτων (μέχρι ~15' αντί μέχρι ~60'). Το Android/Doze
                // μπορεί να καθυστερήσει ΚΑΙ αυτό (βλ. σχόλιο στο scheduleMidnightSnapshotAlarm) — αυτό
                // μικραίνει τον ΜΕΣΟ όρο απώλειας, δεν την εξαλείφει 100%.
                val cal = java.util.Calendar.getInstance()
                cal.add(java.util.Calendar.MINUTE, 15)
                cal.set(java.util.Calendar.SECOND, 20)
                cal.set(java.util.Calendar.MILLISECOND, 0)
                val intent = Intent(context, FytraMidnightSnapshotReceiver::class.java)
                intent.action = ACTION_HOURLY_SAMPLE
                val flags = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S)
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                else
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT
                val pi = android.app.PendingIntent.getBroadcast(context, HOURLY_ALARM_REQUEST_CODE, intent, flags)
                val am = context.getSystemService(android.content.Context.ALARM_SERVICE) as android.app.AlarmManager
                am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, cal.timeInMillis, pi)
                Log.d(TAG, "scheduleHourlySampleAlarm: επόμενο δείγμα " + cal.time)
            } catch (e: Exception) {
                Log.d(TAG, "scheduleHourlySampleAlarm ΕΣΚΑΣΕ: " + e.message)
            }
        }

        @Synchronized
        fun appendHourlySample(context: android.content.Context, tsMs: Long, value: Float) {
            try {
                val sp = context.getSharedPreferences(DAILY_SNAPSHOT_PREFS_NAME, android.content.Context.MODE_PRIVATE)
                val items = (sp.getString(KEY_HOURLY_SAMPLES, "") ?: "").split(";").filter { it.isNotBlank() }.toMutableList()
                items.add(tsMs.toString() + ":" + value.toString())
                while (items.size > HOURLY_MAX_SAMPLES) items.removeAt(0)
                sp.edit().putString(KEY_HOURLY_SAMPLES, items.joinToString(";")).apply()
            } catch (e: Exception) { /* μη κρίσιμο */ }
        }

        // Επιστρέφει (ts, value) ταξινομημένα κατά χρόνο.
        fun readHourlySamples(context: android.content.Context): List<Pair<Long, Float>> {
            return try {
                val sp = context.getSharedPreferences(DAILY_SNAPSHOT_PREFS_NAME, android.content.Context.MODE_PRIVATE)
                (sp.getString(KEY_HOURLY_SAMPLES, "") ?: "").split(";").mapNotNull {
                    val parts = it.split(":")
                    if (parts.size != 2) null else {
                        val t = parts[0].toLongOrNull(); val v = parts[1].toFloatOrNull()
                        if (t == null || v == null) null else Pair(t, v)
                    }
                }.sortedBy { it.first }
            } catch (e: Exception) { emptyList() }
        }

        // Τιμή μετρητή τη στιγμή midMs (π.χ. ακριβώς στα μεσάνυχτα) από τα δύο γειτονικά δείγματα, ή null.
        fun counterValueAt(samples: List<Pair<Long, Float>>, midMs: Long): Float? {
            var before: Pair<Long, Float>? = null
            var after: Pair<Long, Float>? = null
            for (s in samples) {
                if (s.first <= midMs) before = s
                else { after = s; break }
            }
            if (before == null || after == null) return null
            if (after.second < before.second) return null // επανεκκίνηση συσκευής ανάμεσα -> δεν μαντεύουμε
            val span = (after.first - before.first).toDouble()
            if (span <= 0.0) return before.second
            val frac = (midMs - before.first).toDouble() / span
            return (before.second + (after.second - before.second) * frac).toFloat()
        }

        // ΝΕΟ (διαγνωστικό, ζητήθηκε ρητά): κρατά τις τελευταίες ~14 γραμμές για το alarm των μεσάνυχτων σε
        // SharedPreferences (επιβιώνει κλείσιμο/crash), ώστε στο επόμενο άνοιγμα να φαίνεται στα ΙΔΙΑ logs
        // (tag FytraDebug) αν και πότε έτρεξε το alarm, πόση καθυστέρηση είχε και αν πάρθηκε η τιμή.
        fun appendSnapshotDiag(context: android.content.Context, msg: String) {
            try {
                val sp = context.getSharedPreferences(DAILY_SNAPSHOT_PREFS_NAME, android.content.Context.MODE_PRIVATE)
                val stamp = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())
                val lines = (sp.getString("diagLog", "") ?: "").split("\n").filter { it.isNotBlank() }.toMutableList()
                lines.add("$stamp $msg")
                while (lines.size > 14) lines.removeAt(0)
                sp.edit().putString("diagLog", lines.joinToString("\n")).apply()
            } catch (e: Exception) { /* μη κρίσιμο */ }
        }

        // ΝΕΟ (ΔΙΟΡΘΩΣΗ ΚΡΙΣΙΜΟΥ BUG, 12/12 — "περπάτησα πολύ, καταγράφηκαν 0 βήματα"): τα πραγματικά logs
        // έδειξαν ότι το ωριαίο/μεσονύκτιο στιγμιότυπο (takeHourlySample/takeSnapshotAndReschedule στο
        // FytraMidnightSnapshotReceiver.kt) ΑΠΟΤΥΓΧΑΝΕ ΣΥΣΤΗΜΑΤΙΚΑ με TIMEOUT σε αυτή τη συσκευή — ο
        // TYPE_STEP_COUNTER αισθητήρας απλά δεν στέλνει ΤΙΠΟΤΑ αν δεν γίνει ΑΚΡΙΒΩΣ εκείνη τη στιγμή
        // κάποιο νέο βήμα (π.χ. τα μεσάνυχτα, ενώ ο χρήστης κοιμάται — δεν περπατάει κανείς ποτέ ΑΚΡΙΒΩΣ
        // 00:01). Αποτέλεσμα: ΚΑΝΕΝΑ στιγμιότυπο ποτέ αποθηκευμένο (getDailyStepSnapshots άδειο), οπότε
        // το JS δεν είχε ΤΙΠΟΤΑ αξιόπιστο να μοιράσει τα βήματα σωστά στις μέρες μετά από επανεκκίνηση.
        // ΛΥΣΗ: ο ΗΔΗ υπάρχων, μόνιμος listener στο start() (βλ. onSensorChanged/TYPE_STEP_COUNTER
        // παραπάνω) ενημερώνει ΣΥΝΕΧΩΣ το KEY_LAST_RAW_STEP_COUNTER σε ΚΑΘΕ πραγματικό βήμα, όσο ζει η
        // εφαρμογή/το foreground service — ΑΚΟΜΑ ΚΙ ΜΕ ΚΛΕΙΣΤΗ ΟΘΟΝΗ. Επειδή ο μετρητής είναι ΜΟΝΟΤΟΝΙΚΑ
        // αύξων μέσα στο ΙΔΙΟ boot session και αλλάζει ΜΟΝΟ σε πραγματικό βήμα, η ΗΔΗ αποθηκευμένη τιμή
        // είναι ΕΓΓΥΗΜΕΝΑ ακριβώς η "τρέχουσα τιμή ΤΩΡΑ" όσο δεν έχει μεσολαβήσει επανεκκίνηση συσκευής
        // από τότε — δεν χρειάζεται καθόλου νέος listener/αναμονή αισθητήρα για να τη "διαβάσουμε", απλά
        // τη διαβάζουμε απευθείας εδώ. Αυτό εξαλείφει το σενάριο timeout. Επιστρέφει null ΜΟΝΟ αν δεν
        // υπάρχει καμία προηγούμενη τιμή, ή αν έχει μεσολαβήσει επανεκκίνηση συσκευής μετά την
        // αποθήκευσή της (οπότε η τιμή δεν είναι πλέον έγκυρη και ΠΡΕΠΕΙ να ζητηθεί γνήσια φρέσκια τιμή
        // από τον αισθητήρα — ακριβώς όπως πριν, το ΥΠΑΡΧΟΝ timeout-based fallback παραμένει ανέπαφο για
        // αυτή την περίπτωση). ΔΕΝ αγγίζει ΚΑΘΟΛΟΥ το God Mode/v1/v2 filter — μόνο διαβάζει μια τιμή που
        // ΗΔΗ γράφεται από τον ήδη υπάρχοντα διαγνωστικό side-channel.
        //
        // ΔΙΟΡΘΩΣΗ/ΑΣΦΑΛΕΙΑ (ζητήθηκε έμμεσα από την ίδια παρατήρηση — "μήπως μια παλιά τιμή χρησιμοποιηθεί
        // λάθος σαν φρέσκια"): ΔΕΝ αρκεί η τιμή να είναι απλώς "μέσα στο ίδιο boot session" -- αν η
        // εφαρμογή/το foreground service ΔΕΝ ήταν πραγματικά ζωντανά (π.χ. η εφαρμογή ήταν ΕΝΤΕΛΩΣ κλειστή
        // για ώρες, το Android σκότωσε το service λόγω μπαταρίας κ.λπ.), ο μόνιμος listener ΔΕΝ θα είχε
        // καμία ευκαιρία να ενημερώσει την τιμή, οπότε αυτή θα ήταν ΨΕΥΔΩΣ "τρέχουσα" ενώ στην
        // πραγματικότητα είναι ώρες παλιά — χειρότερο από το ΠΑΛΙΟ timeout fallback, που τουλάχιστον
        // προσπαθούσε για μια γνήσια φρέσκια τιμή. Γι' αυτό προστίθεται ΕΠΙΠΛΕΟΝ όριο φρεσκάδας
        // (maxAgeMs, προεπιλογή 20 λεπτά — λίγο πάνω από το διάστημα ωριαίας δειγματοληψίας των 15'):
        // η cached τιμή χρησιμοποιείται ΜΟΝΟ αν γράφτηκε πρόσφατα, πράγμα που συμβαίνει αξιόπιστα ΜΟΝΟ
        // όσο η εφαρμογή/το service είναι πράγματι ζωντανά. Διαφορετικά, πέφτουμε στο ΥΠΑΡΧΟΝ,
        // ανέπαφο listener+timeout fallback -- ΚΑΜΙΑ αλλαγή συμπεριφοράς σε εκείνη την περίπτωση.
        @JvmStatic
        fun readFreshCachedRawCounter(context: android.content.Context, maxAgeMs: Long = 20 * 60 * 1000L): Pair<Float, Long>? {
            return try {
                val prefs = context.getSharedPreferences(CLOSED_APP_PREFS_NAME, android.content.Context.MODE_PRIVATE)
                if (!prefs.contains(KEY_LAST_RAW_STEP_COUNTER)) return null
                val cachedValue = prefs.getFloat(KEY_LAST_RAW_STEP_COUNTER, 0f)
                val cachedTs = prefs.getLong(KEY_LAST_RAW_STEP_COUNTER_TS, 0L)
                if (cachedTs <= 0L) return null
                val nowMs = System.currentTimeMillis()
                // Όριο φρεσκάδας: αν δεν ενημερώθηκε πρόσφατα, δεν την εμπιστευόμαστε (βλ. σχόλιο πάνω).
                if (nowMs - cachedTs > maxAgeMs) return null
                val bootTs = nowMs - android.os.SystemClock.elapsedRealtime()
                // Μικρό περιθώριο ασφαλείας (5s) για ατέλειες συγχρονισμού ανάμεσα στα δύο ρολόγια
                // (wall-clock vs elapsedRealtime) — όχι για να "συγχωρέσουμε" πραγματική επανεκκίνηση.
                if (cachedTs < bootTs - 5000L) return null
                Pair(cachedValue, cachedTs)
            } catch (e: Exception) { null }
        }

        @JvmStatic
        fun scheduleMidnightSnapshotAlarm(context: android.content.Context) {
            try {
                val cal = java.util.Calendar.getInstance()
                cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
                cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
                cal.set(java.util.Calendar.MINUTE, 1)
                cal.set(java.util.Calendar.SECOND, 0)
                cal.set(java.util.Calendar.MILLISECOND, 0)
                val intent = Intent(context, FytraMidnightSnapshotReceiver::class.java)
                intent.action = ACTION_MIDNIGHT_SNAPSHOT
                val flags = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S)
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                else
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT
                val pendingIntent = android.app.PendingIntent.getBroadcast(context, MIDNIGHT_ALARM_REQUEST_CODE, intent, flags)
                val alarmManager = context.getSystemService(android.content.Context.ALARM_SERVICE) as android.app.AlarmManager
                alarmManager.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, cal.timeInMillis, pendingIntent)
                Log.d(TAG, "scheduleMidnightSnapshotAlarm: προγραμματίστηκε για " + cal.time)
                appendSnapshotDiag(context, "alarm προγραμματίστηκε για " + cal.time)
            } catch (e: Exception) {
                Log.d(TAG, "scheduleMidnightSnapshotAlarm ΕΣΚΑΣΕ: " + e.message)
            }
        }

        // ============================================================================
        // ΝΕΟ (ζητήθηκε ρητά, 10/11 — "αυτόματο reset του widget στις 00:00, με επαναλαμβανόμενες
        // προσπάθειες ώστε να μην περιμένουμε έως 30 λεπτά το κανονικό refresh"): ξεχωριστή,
        // ΑΝΕΞΑΡΤΗΤΗ αλυσίδα alarms από το ήδη υπάρχον μεσονυχτιο στιγμιότυπο ιστορικού
        // (ACTION_MIDNIGHT_SNAPSHOT παραπάνω) -- ΕΚΕΙΝΟ αφορά ΜΟΝΟ το ημερήσιο ιστορικό της
        // εφαρμογής (DAILY_SNAPSHOT_*) και ΔΕΝ αγγίζει καθόλου το widget, όπως εξηγήθηκε ρητά.
        // Αυτή η αλυσίδα καλεί ΑΠΕΥΘΕΙΑΣ το ΗΔΗ υπάρχον, αυτο-διορθωτικό
        // FytraStepsWidgetProvider.hardwareCatchUpCore() (ΑΚΡΙΒΩΣ η ίδια λογική που ήδη διορθώνει
        // την "παγωμένη χθεσινή τιμή" σε κάθε κανονικό 30λεπτο refresh/tap) -- ΚΑΜΙΑ νέα λογική
        // μέτρησης/reset εδώ, μόνο ΠΕΡΙΣΣΟΤΕΡΕΣ, πιο πρώιμες ευκαιρίες να εκτελεστεί ΑΥΤΗ η ήδη
        // υπάρχουσα, ελεγμένη λογική γύρω στα μεσάνυχτα, αντί να περιμένουμε το κανονικό 30λεπτο.
        // Μέχρι 10 απόπειρες, κάθε 2 λεπτά (κάλυψη έως ~20 λεπτά μετά τα μεσάνυχτα) -- μετά
        // σταματάει, αφού το κανονικό 30λεπτο refresh λειτουργεί ήδη ως δίχτυ ασφαλείας (βλ.
        // hardwareCatchUpCore στο FytraStepsWidgetProvider.kt).
        // ============================================================================
        const val ACTION_MIDNIGHT_WIDGET_ROLLOVER = "com.fytra.app.ACTION_MIDNIGHT_WIDGET_ROLLOVER"
        const val ACTION_MIDNIGHT_WIDGET_RETRY = "com.fytra.app.ACTION_MIDNIGHT_WIDGET_RETRY"
        const val MIDNIGHT_WIDGET_ROLLOVER_REQUEST_CODE = 78344
        const val MIDNIGHT_WIDGET_RETRY_REQUEST_CODE = 78345
        const val EXTRA_MIDNIGHT_WIDGET_RETRY_ATTEMPT = "midnightWidgetRetryAttempt"
        const val MIDNIGHT_WIDGET_RETRY_MAX_ATTEMPTS = 10
        const val MIDNIGHT_WIDGET_RETRY_INTERVAL_MINUTES = 2

        // Προγραμματίζει την ΠΡΩΤΗ απόπειρα (attempt=0) για το επόμενο μεσάνυχτο (00:01:30 -- 30"
        // μετά το ήδη υπάρχον ACTION_MIDNIGHT_SNAPSHOT, απλά για να μην πυροδοτούνται τα δύο
        // ξεχωριστά alarms ΤΑΥΤΟΧΡΟΝΑ· καμία άλλη σημασία). Idempotent, ίδιο μοτίβο με
        // scheduleMidnightSnapshotAlarm -- ασφαλές να καλείται επανειλημμένα.
        @JvmStatic
        fun scheduleMidnightWidgetRolloverAlarm(context: android.content.Context) {
            try {
                val cal = java.util.Calendar.getInstance()
                cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
                cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
                cal.set(java.util.Calendar.MINUTE, 1)
                cal.set(java.util.Calendar.SECOND, 30)
                cal.set(java.util.Calendar.MILLISECOND, 0)
                val intent = Intent(context, FytraMidnightSnapshotReceiver::class.java)
                intent.action = ACTION_MIDNIGHT_WIDGET_ROLLOVER
                val flags = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S)
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                else
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT
                val pendingIntent = android.app.PendingIntent.getBroadcast(context, MIDNIGHT_WIDGET_ROLLOVER_REQUEST_CODE, intent, flags)
                val alarmManager = context.getSystemService(android.content.Context.ALARM_SERVICE) as android.app.AlarmManager
                alarmManager.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, cal.timeInMillis, pendingIntent)
                Log.d(TAG, "scheduleMidnightWidgetRolloverAlarm: προγραμματίστηκε για " + cal.time)
                // ΝΕΟ (ζητήθηκε ρητά, 11/11): persistent καταγραφή (επιβιώνει logcat rollover/κλείσιμο),
                // ίδιο μοτίβο με τα υπόλοιπα WIDGET_ROLLOVER diag -- ώστε να φαίνεται ΠΑΝΤΑ, στο επόμενο
                // άνοιγμα της εφαρμογής, για ΠΟΙΑ νύχτα όντως οπλίστηκε αυτό το alarm.
                appendSnapshotDiag(context, "WIDGET_ROLLOVER οπλίστηκε (πρώτη απόπειρα) για " + cal.time)
            } catch (e: Exception) {
                Log.d(TAG, "scheduleMidnightWidgetRolloverAlarm ΕΣΚΑΣΕ: " + e.message)
            }
        }

        // Προγραμματίζει την ΕΠΟΜΕΝΗ απόπειρα (attempt = 1..MIDNIGHT_WIDGET_RETRY_MAX_ATTEMPTS),
        // MIDNIGHT_WIDGET_RETRY_INTERVAL_MINUTES λεπτά από ΤΩΡΑ (όχι από τα μεσάνυχτα).
        @JvmStatic
        fun scheduleMidnightWidgetRetryAlarm(context: android.content.Context, attempt: Int) {
            try {
                val cal = java.util.Calendar.getInstance()
                cal.add(java.util.Calendar.MINUTE, MIDNIGHT_WIDGET_RETRY_INTERVAL_MINUTES)
                val intent = Intent(context, FytraMidnightSnapshotReceiver::class.java)
                intent.action = ACTION_MIDNIGHT_WIDGET_RETRY
                intent.putExtra(EXTRA_MIDNIGHT_WIDGET_RETRY_ATTEMPT, attempt)
                val flags = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S)
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                else
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT
                val pendingIntent = android.app.PendingIntent.getBroadcast(context, MIDNIGHT_WIDGET_RETRY_REQUEST_CODE, intent, flags)
                val alarmManager = context.getSystemService(android.content.Context.ALARM_SERVICE) as android.app.AlarmManager
                alarmManager.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, cal.timeInMillis, pendingIntent)
                Log.d(TAG, "scheduleMidnightWidgetRetryAlarm: απόπειρα #$attempt προγραμματίστηκε για " + cal.time)
                appendSnapshotDiag(context, "WIDGET_ROLLOVER απόπειρα #$attempt προγραμματίστηκε για " + cal.time)
            } catch (e: Exception) {
                Log.d(TAG, "scheduleMidnightWidgetRetryAlarm ΕΣΚΑΣΕ: " + e.message)
            }
        }

        // ============================================================================
        // ΚΕΝΤΡΙΚΗ ΡΥΘΜΙΣΗ v2 (FYTRA STEP ENGINE v2 — SHADOW MODE)
        // Όλες οι σταθερές του v2 εδώ, με σχόλιο μονάδας/σκοπού — καμία "μαγική τιμή" σκόρπια στον κώδικα.
        // ΚΑΜΙΑ από αυτές δεν επηρεάζει το πραγματικό (v1/legacy) μέτρημα — μόνο το παράλληλο v2 shadow.
        // ============================================================================
        const val V2_TARGET_WINDOW_SEC = 2.0            // πόσα δευτερόλεπτα ιστορικού κρατάμε για περιοδικότητα/robust στατιστικές
        const val V2_MIN_BUFFER_SAMPLES = 20             // ελάχιστο μέγεθος ring buffer (ασφάλεια σε πολύ αργή δειγματοληψία)
        const val V2_MAX_BUFFER_SAMPLES = 400            // μέγιστο μέγεθος ring buffer (ασφάλεια σε πολύ γρήγορη δειγματοληψία/μνήμη)
        const val V2_AUTOCORR_MIN_LAG_SEC = 0.25         // ταχύτατο βήμα/τρέξιμο (~240 βήματα/λεπτό όριο ασφαλείας)
        const val V2_AUTOCORR_MAX_LAG_SEC = 1.10         // πολύ αργό βάδισμα (~55 βήματα/λεπτό όριο ασφαλείας)
        // ΔΙΟΡΘΩΘΗΚΕ (μετά από 2ο πραγματικό shadow test με πλήρη διαγνωστικά): το αρχικό 0.35 ήταν καθαρή
        // υπόθεση, ΟΧΙ μέτρηση. Τα πραγματικά logs έδειξαν ότι το κανονικό περπάτημα με το κινητό στο χέρι
        // (όχι σταθεροποιημένο) δίνει periodicity συνήθως 0.13-0.31 — πολύ πιο θορυβώδες σήμα απ' όσο
        // υποθέσαμε. Ξεκάθαρα μη-περπάτημα (μεγάλα κενά/artifacts) έδειξε 0.03-0.08. Νέο όριο ανάμεσα στα
        // δύο, βασισμένο σε πραγματικά δεδομένα.
        const val V2_AUTOCORR_MIN_PERIODICITY = 0.10     // ελάχιστη κανονικοποιημένη συσχέτιση [0..1] — αναθεωρήθηκε από 0.35 σε 0.10 βάσει πραγματικών μετρήσεων
        const val V2_AUTOCORR_RECOMPUTE_EVERY_N = 8      // υπολογίζουμε autocorrelation κάθε Ν δείγματα (έλεγχος κόστους CPU), όχι σε κάθε δείγμα
        // ΔΙΟΡΘΩΘΗΚΕ (μετά από 4ο πραγματικό test με χρονομετρημένες φάσεις): η "βάση" προσαρμοζόταν
        // πολύ γρήγορα (~1 δευτ.) πάνω σε ΟΠΟΙΑΔΗΠΟΤΕ παρατεταμένη κίνηση (είτε περπάτημα είτε κούνημα),
        // οπότε ΠΟΤΕ δεν "εκπλησσόταν" αρκετά ώστε να τιμωρήσει το κούνημα — παρόλο που τα πραγματικά
        // δεδομένα δείχνουν καθαρή διαφορά (gyroRms ~8-11 στο κούνημα έναντι ~2-3 στο τρέξιμο). Πολύ πιο
        // αργή προσαρμογή τώρα, ώστε η βάση να αντιπροσωπεύει το "πραγματικά ήσυχο" επίπεδο για πολύ
        // περισσότερη ώρα, δίνοντας στο γυροσκόπιο πραγματική ευκαιρία να ξεχωρίσει παρατεταμένο κούνημα.
        const val V2_GYRO_BASELINE_ALPHA = 0.999         // ~20 δευτ. σταθερά προσαρμογής (πριν: 0.98 ≈ 1 δευτ.)
        // ΔΙΟΡΘΩΘΗΚΕ (μετά από πραγματικό shadow test): το αρχικό όριο (2.6x) ήταν πολύ αυστηρό — το φυσιολογικό
        // κούνημα χεριού ΚΑΤΑ το περπάτημα ανεβάζει το γυροσκόπιο πολύ πάνω από τη "ήσυχη" βάση, οπότε η πύλη
        // απέρριπτε ΚΑΘΕ πραγματικό βήμα, όχι μόνο τυχαίες χειρονομίες. Χαλαρώνουμε δραστικά μέχρι να έχουμε
        // πραγματικά δεδομένα σύγκρισης ΓΙΑ ΝΑ βαθμονομήσουμε σωστά — προτιμότερο να ΜΗΝ γίνεται καθόλου
        // αυστηρός φραγμός τώρα, παρά να μπλοκάρει αδίκως πραγματικό βάδισμα.
        // ΔΙΟΡΘΩΘΗΚΕ (μετά από πραγματικό test όπου ΟΛΟ το session ήταν κούνημα, χωρίς καμία στιγμή ηρεμίας
        // πριν): η βάση "κυνηγούσε" το ίδιο το σταθερό κούνημα προς τα πάνω (0.59->1.77), οπότε η αναλογία
        // ΠΟΤΕ δεν έφτανε το παλιό όριο 6.0x, αν και το ακατέργαστο γυροσκόπιο ήταν ξεκάθαρα ασυνήθιστο
        // (gyroRms 2.6-9.6, έναντι 0.2-2.0 σε πραγματικό περπάτημα). Χαμηλότερο όριο τώρα, ΣΥΝ ανώτατο
        // όριο στη βάση παρακάτω (V2_GYRO_BASELINE_MAX_CAP) ώστε να ΜΗΝ μπορεί ποτέ να "μάθει" ότι το
        // κούνημα είναι φυσιολογικό, όποια κι αν είναι η αρχική στιγμή που ξεκίνησε.
        const val V2_GYRO_HIGH_RATIO = 3.0               // πόσες φορές πάνω από τη βάση θεωρείται "έντονη περιστροφή"
        const val V2_GYRO_BASELINE_MAX_CAP = 1.0         // απόλυτο ανώτατο όριο για τη "ήσυχη" βάση (διασταυρώθηκε με πραγματικά δεδομένα περπατήματος, όπου η βάση φτάνει φυσιολογικά ~1.0-1.2 — χαμηλότερο καπάκι θα παραμόρφωνε άδικα το πραγματικό περπάτημα)
        const val V2_GYRO_PENALTY_REJECT_ABOVE = 0.85    // πόσο υψηλή πρέπει να είναι η ποινή για να απορριφθεί ΤΕΛΙΚΑ ένα χτύπημα (πολύ πιο ανεκτικό από πριν)
        // ΔΙΟΡΘΩΘΗΚΕ (μετά από 3ο πραγματικό shadow test): το v2 έχανε πολλά πραγματικά βήματα (90 vs 20 σε
        // πραγματικό περπάτημα) — μόνο 1 "V2_REJECT" σε όλη τη συνεδρία σημαίνει ότι σπάνια έφτανε καν σε
        // υποψήφιο "χτύπημα" εξαρχής, άρα το ίδιο το κατώφλι έντασης ήταν πιο αυστηρό απ' όσο χρειαζόταν.
        const val V2_MEDIAN_MAD_K = 2.2                  // χαλαρώθηκε από 3.2 βάσει πραγματικών μετρήσεων (λιγότερα χαμένα βήματα)
        const val V2_MIN_THRESHOLD = 0.30                // απόλυτο ελάχιστο κατώφλι έντασης (ίδιες μονάδες με v1)
        const val V2_MAX_THRESHOLD = 6.0                 // απόλυτο μέγιστο κατώφλι έντασης — ασφάλεια ενάντια σε ακραία δεδομένα
        // ΝΕΟ (μετά από 3ο test): βρέθηκε ψευδές θετικό (4 "βήματα" v2 μέσα στα πρώτα 3-4 δευτ. της σεσίας,
        // ΠΡΙΝ το πραγματικό μετρήσει έστω 1) — πιθανότατα επειδή η "ήσυχη βάση" του γυροσκοπίου δεν είχε
        // προλάβει ακόμα να προσαρμοστεί από την αρχική γενική τιμή στο πραγματικό ήσυχο επίπεδο αυτής της
        // συγκεκριμένης συσκευής/κράτησης. Αγνοούμε υποψήφια χτυπήματα τις πρώτες στιγμές μετά το start().
        const val V2_STARTUP_GRACE_PERIOD_MS = 1500L
        const val V2_MIN_STEP_INTERVAL_MS = 300L         // ίδιο απόλυτο όριο ασφαλείας με v1 (~200 βήματα/λεπτό)
        const val V2_MAX_STEP_INTERVAL_MS = 2000L        // ΠΛΑΤΥΤΕΡΟ από το v1 (850ms) -> δεν αποκλείει ηλικιωμένους/πολύ αργό βάδισμα
        const val V2_MAX_INTERVAL_RATIO_CHANGE = 1.8     // ελαφρώς πιο ανεκτικό από v1 (1.6)
        const val V2_REQUIRED_CONSECUTIVE = 3            // ίδιο ξεκίνημα με v1 — η βελτίωση είναι η ποιότητα κάθε ελέγχου
        const val V2_LOG_EVERY_N_LEGACY_STEPS = 5        // πόσο συχνά καταγράφουμε σύγκριση legacy/v2 στα logs

        // ============================================================================
        // ΝΕΟ: ΣΤΑΘΜΙΣΜΕΝΗ ΒΑΘΜΟΛΟΓΙΑ ΕΜΠΙΣΤΟΣΥΝΗΣ (walk confidence score) — αντικαθιστά την παλιά αλυσίδα
        // "περιοδικότητα ΚΑΙ γυροσκόπιο πρέπει ΚΑΙ ΤΑ ΔΥΟ να περάσουν" με ένα σταθμισμένο άθροισμα.
        // Το διάστημα/αναλογία ΠΑΡΑΜΕΝΟΥΝ απόλυτες πύλες (δεν αλλάζουν) — μόνο η περιοδικότητα+γυροσκόπιο
        // συνδυάζονται πλέον ΠΡΟΣΘΕΤΙΚΑ, ώστε ένα αδύναμο σήμα σε ΕΝΑ εργαλείο να μην απορρίπτει αυτόματα
        // το βήμα — έτσι μπορούμε να προσθέτουμε κι άλλα εργαλεία στο μέλλον χωρίς να "κολλαρίζουν" μεταξύ τους.
        // ============================================================================
        const val V2_WEIGHT_PERIODICITY = 0.65           // βάρος περιοδικότητας στη συνολική βαθμολογία [0..1]
        const val V2_WEIGHT_GYRO = 0.35                  // βάρος γυροσκοπίου (1 - ποινή) στη συνολική βαθμολογία [0..1]
        const val V2_MIN_WALK_CONFIDENCE = 0.45          // ελάχιστη συνολική βαθμολογία [0..1] για αποδοχή — αρχική εκτίμηση, θα βαθμονομηθεί με νέα πραγματικά δεδομένα

        // ============================================================================
        // ΝΕΟ: ΒΑΡΟΜΕΤΡΟ ΩΣ ΤΕΛΙΚΟΣ ΕΠΙΒΕΒΑΙΩΤΗΣ ΟΜΑΔΑΣ ΒΗΜΑΤΩΝ (bout-level, ΟΧΙ ανά μεμονωμένο βήμα).
        // Η αλλαγή πίεσης από ΕΝΑ βήμα είναι πολύ μικρή/θορυβώδης για αξιόπιστη ανά-βήμα απόφαση, αλλά σε
        // ομάδες βημάτων (π.χ. 5-10) μια πραγματική μετακίνηση στο χώρο αφήνει ένα συνεπές, μετρήσιμο ίχνος
        // — κάτι που ΚΑΝΕΝΑ κούνημα χεριού δεν μπορεί ποτέ να αναπαράγει (δεν αλλάζει πραγματικό υψόμετρο).
        // ΠΡΟΣ ΤΟ ΠΑΡΟΝ: μόνο ΔΙΑΓΝΩΣΤΙΚΗ καταγραφή (shadow) — ΔΕΝ απορρίπτει ή εγκρίνει τίποτα ακόμα,
        // μέχρι να έχουμε πραγματικά δεδομένα σύγκρισης.
        const val V2_BAROMETER_BUFFER_MAX = 300          // μέγιστο μέγεθος ιστορικού πίεσης (ασφάλεια μνήμης)
        const val V2_BAROMETER_TREND_WINDOW_MS = 8000L   // παράθυρο ανάλυσης τάσης πίεσης (8 δευτ. ≈ αρκετά βήματα)

        // ============================================================================
        // "GOD MODE" — τελικό φρένο ανάγκης πάνω στο v1, βασισμένο σε ΠΡΑΓΜΑΤΙΚΑ δεδομένα από τα
        // χρονομετρημένα τεστ. Βλ. πλήρες σχόλιο στο godModeShouldSuppressCredit().
        // ============================================================================
        // ΔΙΟΡΘΩΘΗΚΕ (μετά από πραγματικό test): το παράθυρο των 6 χρειαζόταν πολλή ώρα να "γεμίσει" πριν
        // αντιδράσει, αφήνοντας "ριπές" από 3-10 φανταστικά βήματα να περνούν κάθε φορά που η βάση μόλις
        // είχε ενημερωθεί ή η ένταση κούνησης είχε μια στιγμιαία, μικρή πτώση. Μικρότερο παράθυρο +
        // χαμηλότερο όριο = αντιδρά πολύ πιο γρήγορα. ΑΣΦΑΛΕΣ για πραγματικό περπάτημα, αφού εκεί το
        // gyroPenalty παραμένει ΠΑΝΤΑ 0 (η αναλογία δεν ξεπερνάει ποτέ το 3.0x) — δεν αλλάζει τίποτα σε
        // αυτό, όποιο κι αν είναι το όριο εδώ.
        // ΔΙΟΡΘΩΘΗΚΕ (μετά από επιτυχημένο test): το προηγούμενο 4/0.6 δούλεψε πολύ καλά μετά τα πρώτα
        // ~155 δευτερόλεπτα, αλλά χρειαζόταν λίγο χρόνο "ζεστάματος" στην αρχή κάθε νέας συνεδρίας πριν
        // αρχίσει να μπλοκάρει σταθερά. Ακόμα μικρότερο παράθυρο + χαμηλότερο όριο = αντιδρά σχεδόν
        // αμέσως. Παραμένει ΑΣΦΑΛΕΣ για πραγματικό περπάτημα, αφού εκεί το gyroPenalty είναι πάντα 0.
        const val GODMODE_GYRO_WINDOW = 3                // πόσα διαδοχικά ήδη-εγκεκριμένα "βήματα" εξετάζουμε
        const val GODMODE_GYRO_SUSPECT_THRESHOLD = 0.45  // μέσος όρος gyroPenalty πάνω από αυτό = σταθερά ύποπτο
        const val GODMODE_BAROMETER_CONFIRM_HPA = 0.03   // μεταβολή πίεσης (hPa) που θεωρείται αδιάψευστη απόδειξη πραγματικής μετακίνησης

        // ΝΕΟ (μετά από πραγματικό test): βρέθηκε ότι κάποιος μπορεί να αλλάξει τρόπο κουνήματος στα μισά
        // (από περιστροφικό σε πιο κάθετο/χτυπητό) και να αποφύγει ΕΝΤΕΛΩΣ το γυροσκόπιο (gyroPenalty≈0),
        // ενώ ταυτόχρονα παράγει ΑΣΥΝΗΘΙΣΤΑ υψηλή ένταση (πολύ πάνω από φυσιολογικό περπάτημα, βλ. δεδομένα:
        // πραγματικά βήματα σε όλα τα τεστ μας ήταν σχεδόν πάντα κάτω από ~2.5-3.0). Δεύτερο, ΑΝΕΞΑΡΤΗΤΟ
        // μονοπάτι υποψίας — αρκεί το ΕΝΑ από τα δύο (γυροσκόπιο Ή ένταση) για να ενεργοποιηθεί ο έλεγχος
        // βαρομέτρου, όχι και τα δύο μαζί.
        const val GODMODE_AMPLITUDE_WINDOW = 6            // πόσα διαδοχικά ήδη-εγκεκριμένα "βήματα" εξετάζουμε
        const val GODMODE_AMPLITUDE_SUSPECT_THRESHOLD = 3.0 // μέση ένταση πάνω από αυτό = ασυνήθιστα υψηλή, ύποπτη

        // ΝΕΟ (ΠΡΑΓΜΑΤΙΚΟ, τρίτο μονοπάτι υποψίας): αν το κινητό μείνει σχεδόν εντελώς οριζόντιο
        // (παράλληλα στο έδαφος) για πολλά συνεχόμενα "βήματα", είναι φυσικά αδύνατο να είναι πραγματικό
        // περπάτημα -- κανείς δεν περπατάει κρατώντας μόνιμα το κινητό σαν δίσκο. Μεγαλύτερο παράθυρο
        // (10, όχι 4-6) γιατί εδώ ΔΕΝ χρειάζεται γρήγορη αντίδραση -- η οριζόντια θέση είναι από μόνη της
        // ήδη σπάνια σε πραγματική χρήση, οπότε δεν χρειάζεται να "πιάσουμε" νωρίς σαν το κούνημα χεριού.
        const val GODMODE_HORIZONTAL_WINDOW = 5
        const val GODMODE_HORIZONTAL_SUSPECT_THRESHOLD = 0.85
        // ΝΕΟ: αν μια μεμονωμένη τιμή δείξει έστω και ελάχιστη κλίση (κάτω από αυτό), αδειάζουμε αμέσως
        // όλη τη λίστα -- δεν περιμένουμε τον μέσο όρο να "ξεπλυθεί" σταδιακά μέσα σε πολλά βήματα.
        const val GODMODE_HORIZONTAL_ESCAPE_THRESHOLD = 0.90

        // ============================================================================
        // ΝΕΟ: PHASE-CORRELATION ΓΥΡΟΣΚΟΠΙΟΥ — τρίτο, πειραματικό εργαλείο. ΠΡΟΣ ΤΟ ΠΑΡΟΝ ΜΟΝΟ ΔΙΑΓΝΩΣΤΙΚΟ
        // (καταγραφή σε logs), ΔΕΝ επηρεάζει ακόμα το πραγματικό μέτρημα — βλ. πλήρη εξήγηση στο σχόλιο
        // πάνω από τη συνάρτηση recordPhaseCorrelation(). Ο λόγος που ΔΕΝ το ενεργοποιούμε κατευθείαν σαν
        // 4ο μονοπάτι υποψίας: υπάρχει πραγματικός κίνδυνος να μπερδέψει το "κρατάω το κινητό πολύ σταθερά
        // ενώ περπατάω απαλά" (πραγματικό, θέλουμε να μετράει) με το "χτυπάω το κινητό χωρίς να περπατάω"
        // (ψεύτικο, θέλουμε να ΜΗΝ μετράει) — και τα δύο μπορεί να δείξουν ελάχιστη περιστροφή. Πρώτα
        // χρειαζόμαστε πραγματικά δεδομένα σύγκρισης, ΑΚΡΙΒΩΣ όπως κάναμε με κάθε άλλο εργαλείο μέχρι τώρα.
        // ============================================================================
        const val PHASE_GYRO_PEAK_MIN_INTERVAL_MS = 150L   // ελάχιστο διάστημα ανάμεσα σε διαδοχικές "κορυφές" γυροσκοπίου (αποφυγή διπλοκαταμέτρησης θορύβου)
        const val PHASE_MATCH_WINDOW_MS = 400L             // πόσο κοντά (σε ms) πρέπει να είναι μια κορυφή γυροσκοπίου σε ένα βήμα για να θεωρηθεί "ταίριασμα"
        const val PHASE_HISTORY_SIZE = 6                   // πόσα πρόσφατα βήματα εξετάζουμε για τον ρυθμό ταιριάσματος

        // ============================================================================
        // ΝΕΟ: ΣΥΝΕΠΕΙΑ ΚΑΤΕΥΘΥΝΣΗΣ ΑΝΑ ΑΞΟΝΑ (X/Y/Z) — τέταρτο, πειραματικό εργαλείο. ΜΟΝΟ ΔΙΑΓΝΩΣΤΙΚΟ
        // προς το παρόν (καταγραφή σε logs), ΔΕΝ επηρεάζει το πραγματικό μέτρημα ακόμα.
        // Η ιδέα: ένα χτύπημα στο ίδιο σημείο του κινητού παράγει δύναμη σχεδόν πάντα από την ΙΔΙΑ
        // ακριβώς κατεύθυνση κάθε φορά. Ένα πραγματικό βήμα, επειδή το σώμα κινείται σε 3 διαστάσεις
        // ταυτόχρονα (κάθετη αναπήδηση + οριζόντια κίνηση + πλάγια ταλάντωση χεριού), έχει φυσιολογικά
        // λίγο διαφορετική κατεύθυνση σε κάθε βήμα. Μετράμε το πόσο "όμοια" είναι η κατεύθυνση διαδοχικών
        // χτυπημάτων (συνημιτονική ομοιότητα, 1.0 = πανομοιότυπη κατεύθυνση, 0.0 = εντελώς διαφορετική).
        // ============================================================================
        const val AXIS_DIRECTION_HISTORY_SIZE = 6           // πόσα πρόσφατα βήματα εξετάζουμε για μέση ομοιότητα κατεύθυνσης

        // ============================================================================
        // ΝΕΟ: ΟΡΙΖΟΝΤΙΑ ΚΛΙΣΗ (HORIZONTAL_ORIENTATION) — έκτο, πειραματικό εργαλείο, ΜΟΝΟ ΔΙΑΓΝΩΣΤΙΚΟ.
        // ΔΙΑΦΟΡΕΤΙΚΟ από το GRAVITY_DRIFT: αυτό δεν μετράει ΑΛΛΑΓΗ στάσης με τον χρόνο — μετράει τη
        // ΤΡΕΧΟΥΣΑ θέση του κινητού ΤΩΡΑ. Αν το κινητό είναι σχεδόν επίπεδο (οριζόντιο, σαν να είναι πάνω
        // σε τραπέζι), το "κάτω" (βαρύτητα) δείχνει σχεδόν αποκλειστικά προς τον άξονα Z (μέσα από την
        // οθόνη), όχι προς τους άξονες X/Y. Το φυσικό περπάτημα σπάνια κρατάει το κινητό έτσι.
        // ============================================================================
        const val HORIZONTAL_ORIENTATION_HISTORY_SIZE = 6

        // ============================================================================
        // ΝΕΟ: ΣΥΝΕΠΕΙΑ ΕΝΤΑΣΗΣ (AMPLITUDE_CONSISTENCY) — έβδομο, πειραματικό εργαλείο, ΜΟΝΟ ΔΙΑΓΝΩΣΤΙΚΟ.
        // Μετράει πόσο ελάχιστα διαφέρει η ένταση διαδοχικών χτυπημάτων μεταξύ τους (ως ποσοστό της μέσης
        // έντασης). Χαμηλή διακύμανση = ύποπτα «πανομοιότυπα» χτυπήματα.
        // ============================================================================
        const val AMPLITUDE_CONSISTENCY_HISTORY_SIZE = 6

        // ============================================================================
        // ΝΕΟ: ΗΣΥΧΙΑ ΑΝΑΜΕΣΑ ΣΕ ΒΗΜΑΤΑ (INTER_STEP_STILLNESS) — όγδοο, πειραματικό εργαλείο, ΜΟΝΟ
        // ΔΙΑΓΝΩΣΤΙΚΟ. Μετράει πόσο "ήσυχο" (χωρίς κίνηση) είναι το κινητό στο χρονικό διάστημα ΑΝΑΜΕΣΑ
        // σε δύο διαδοχικά υποψήφια βήματα -- όχι στην ίδια τη στιγμή του χτυπήματος. Το πραγματικό σώμα
        // δεν "ηρεμεί" ποτέ εντελώς ανάμεσα σε βήματα (αναπνοή, ταλάντωση, ανακατανομή βάρους). Ένας
        // πραγματικά ακίνητος χρήστης που μόνο χτυπάει θα δείχνει σχεδόν απόλυτη ησυχία ανάμεσα.
        // ============================================================================

        // ============================================================================
        // ΝΕΟ: "ΑΚΙΝΗΣΙΑ ΣΤΑΣΗΣ" (gravity drift) — πέμπτο, πειραματικό εργαλείο. ΜΟΝΟ ΔΙΑΓΝΩΣΤΙΚΟ προς το
        // παρόν. Η ιδέα: ακόμα κι αν κρατάς το χέρι "σταθερό", το πραγματικό περπάτημα μετατοπίζει
        // σταδιακά το κέντρο βάρους του σώματος, αλλάζοντας ελαφρώς την κλίση του κινητού ως προς το
        // έδαφος στη διάρκεια πολλών βημάτων. Αν κάποιος είναι ΕΝΤΕΛΩΣ ακίνητος και μόνο χτυπάει με το
        // δάχτυλο, η "κλίση" (κατεύθυνση βαρύτητας όπως τη μετράει το κινητό) θα παραμένει σχεδόν πάγια.
        // ΔΕΝ αγγίζει καθόλου το ήδη υπάρχον φίλτρο βαρύτητας (gravity[]) που χρησιμοποιεί το v1 —
        // απλώς "φωτογραφίζει" την ήδη υπολογισμένη τιμή περιοδικά, για σύγκριση.
        // ============================================================================
        const val GRAVITY_DRIFT_WINDOW_MS = 8000L           // παράθυρο ανάλυσης (8 δευτ. ≈ αρκετά βήματα)
        const val GRAVITY_DRIFT_BUFFER_MAX = 200            // μέγιστο μέγεθος ιστορικού (ασφάλεια μνήμης)
    }

    private lateinit var sensorManager: SensorManager

    // Οι "επίσημοι" αισθητήρες βημάτων της Samsung — τους κρατάμε ΜΟΝΟ για διαγνωστικά logs πλέον.
    private var stepCounterSensor: Sensor? = null
    private var stepDetectorSensor: Sensor? = null
    private var loadError: String? = null

    // Δικός μας, native αλγόριθμος μέτρησης βημάτων πάνω στον απλό επιταχυνσιόμετρο (accelerometer).
    private var linearAccelSensor: Sensor? = null
    private var rawAccelSensor: Sensor? = null
    private var usingLinearAccel = false

    // ΝΕΟ (v2, μόνο διαγνωστικά/βελτίωση ποιότητας gravity — ΔΕΝ αλλάζει το v1 μέτρημα).
    private var osGravitySensor: Sensor? = null
    private var osGravity = FloatArray(3)
    private var osGravityAvailable = false

    // ΝΕΟ (v2 ΜΟΝΟ): γυροσκόπιο για anti-gesture/anti-rotation scoring.
    private var gyroSensor: Sensor? = null
    private var hasGyroscope = false
    private var gyroBaselineRms = 0.02
    private var latestGyroRms = 0.0

    // ΝΕΟ (v2 ΜΟΝΟ, shadow/διαγνωστικό προς το παρόν): βαρόμετρο ως τελικός επιβεβαιωτής ΟΜΑΔΩΝ βημάτων —
    // βλ. σχόλιο στις σταθερές V2_BAROMETER_* παραπάνω.
    private var barometerSensor: Sensor? = null
    private var hasBarometer = false
    private var barometerHistory = ArrayDeque<Pair<Long, Float>>() // (timestampMs, hPa), bounded size

    // ΝΕΟ (phase-correlation, μόνο διαγνωστικό προς το παρόν): κρατάμε πότε συνέβη η τελευταία "κορυφή"
    // περιστροφής γυροσκοπίου, ώστε να ελέγχουμε αν βρίσκεται κοντά χρονικά σε κάθε πιστωμένο βήμα.
    private var lastGyroPeakTimeMs = 0L
    private var gyroRisingForPeak = false
    private val recentPhaseMatches = ArrayDeque<Boolean>() // true = βρέθηκε κοντινή κορυφή γυροσκοπίου, false = καμία

    // ΝΕΟ (συνέπεια κατεύθυνσης ανά άξονα, ΜΟΝΟ διαγνωστικό προς το παρόν): η κανονικοποιημένη κατεύθυνση
    // (x,y,z) του προηγούμενου "χτυπήματος", και το πρόσφατο ιστορικό ομοιότητας διαδοχικών κατευθύνσεων.
    private var lastPeakDirection: DoubleArray? = null
    private val recentDirectionSimilarities = ArrayDeque<Double>()

    // ΝΕΟ (καθετότητα, ΜΟΝΟ διαγνωστικό προς το παρόν): τι ποσοστό της δύναμης του τελευταίου δείγματος
    // ήταν κάθετο — ενημερώνεται σε κάθε δείγμα, καταγράφεται στο ιστορικό μόνο στα υποψήφια χτυπήματα.
    private var lastVerticalityRatio = 1.0
    private val recentVerticalityRatios = ArrayDeque<Double>()

    // ΝΕΟ (ακινησία στάσης, ΜΟΝΟ διαγνωστικό): ιστορικό στιγμιότυπων της κατεύθυνσης βαρύτητας
    // (χρόνος, [x,y,z]) — ΔΕΝ επηρεάζει καθόλου το ήδη υπάρχον φίλτρο gravity[] του v1.
    private val gravityHistory = ArrayDeque<Pair<Long, FloatArray>>()

    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null
    // ΝΕΟ (v2 μόνο): ΞΕΧΩΡΙΣΤΟ background thread για gravity/gyroscope, ώστε το thread του επιταχυνσιόμετρου
    // (που τροφοδοτεί το ΠΑΡΑΓΩΓΙΚΟ v1 μέτρημα) να ΜΗΝ επιβαρύνεται καθόλου από επιπλέον sensor events —
    // πλήρης απομόνωση, ίδιος ακριβώς χρονισμός με πριν την προσθήκη του v2.
    private var v2AuxSensorThread: HandlerThread? = null
    private var v2AuxSensorHandler: Handler? = null

    // --- Κατάσταση του αλγορίθμου ανίχνευσης βήματος v1 (peak detection με προσαρμοστικό όριο) ---
    // ΑΥΤΟ ΤΟ ΤΜΗΜΑ ΕΙΝΑΙ 100% ΑΝΕΠΑΦΟ ΑΠΟ ΤΗΝ ΠΡΟΗΓΟΥΜΕΝΗ, ΔΟΚΙΜΑΣΜΕΝΗ ΕΚΔΟΣΗ.
    private var gravity = FloatArray(3)
    private var gravityInit = false
    private var vSmooth = 0.0
    private var vSmoothInit = false

    // ΝΕΟ (ακινησία στάσης, ΜΟΝΟ ΔΙΑΓΝΩΣΤΙΚΟ): ΞΕΧΩΡΙΣΤΟ, ΠΟΛΥ ΑΡΓΟ φίλτρο βαρύτητας — ΔΕΝ είναι το ίδιο
    // με το gravity[] παραπάνω. Το gravity[] (πάνω) είναι γρήγορο (alpha=0.8) και προορίζεται για το
    // πραγματικό μέτρημα βημάτων — ΔΕΝ το αγγίζουμε ΚΑΘΟΛΟΥ. Αυτό εδώ είναι ΞΕΧΩΡΙΣΤΗ μεταβλητή, πολύ πιο
    // αργή (alpha=0.995, ~2 δευτ. σταθερά προσαρμογής), ώστε να μην "μολύνεται" από μεμονωμένα χτυπήματα —
    // χρησιμοποιείται ΜΟΝΟ από το recordGravityDrift() παρακάτω, πουθενά αλλού.
    private var slowGravity = FloatArray(3)
    private var slowGravityInit = false

    // ΝΕΟ (οριζόντια κλίση, ΜΟΝΟ διαγνωστικό): ιστορικό του ποσοστού βαρύτητας που έπεφτε στον άξονα Z
    // (μέσα-έξω από την οθόνη) σε σχέση με το σύνολο -- 1.0 = κινητό εντελώς επίπεδο/οριζόντιο.
    private val recentHorizontalRatios = ArrayDeque<Double>()
    private var lastHorizontalRatio = 0.0

    // ΝΕΟ (ΠΡΑΓΜΑΤΙΚΟ φρένο, όχι πια μόνο διαγνωστικό): ξεχωριστό παράθυρο για το God Mode, ίδιας
    // λογικής με recentGyroPenalties/recentAmplitudes -- 10 συνεχόμενα "βήματα" με το κινητό σχεδόν
    // εντελώς οριζόντιο θεωρείται φυσικά αδύνατο για πραγματικό περπάτημα.
    private val recentHorizontalForGodMode = ArrayDeque<Double>()

    // ΝΕΟ (συνέπεια έντασης, ΜΟΝΟ διαγνωστικό): ιστορικό των τελευταίων εντάσεων για να δούμε πόσο
    // ελάχιστα διαφέρουν μεταξύ τους (συντελεστής διακύμανσης).
    private val recentAmplitudesForConsistency = ArrayDeque<Double>()

    // ΝΕΟ (ησυχία ανάμεσα σε βήματα, ΜΟΝΟ διαγνωστικό): συσσωρεύει το επίπεδο κίνησης ΣΕ ΚΑΘΕ δείγμα
    // (όχι μόνο στα χτυπήματα), από το προηγούμενο "βήμα" μέχρι τώρα — μηδενίζεται σε κάθε νέο χτύπημα.
    private var interStepEnergySum = 0.0
    private var interStepSampleCount = 0
    private var trendSlow = 0.0
    private var trendInit = false
    private var lastSampleSign = 0
    private var lastRisingZeroCrossMs = 0L
    private val ZERO_CROSS_TO_PEAK_MAX_MS = 400L
    private var lowPassMag = 0.0
    private var lowPassInit = false
    private var ampEstimate = 1.2
    private var rising = false
    private var lastPeakTimeMs = 0L
    private var internalStepCount = 0L
    private var algoEventCount = 0L
    private var usingVerticalProjection = false

    // ΝΕΟ (5/11, ζητήθηκε ρητά — "το widget να ανανεώνεται ζωντανά ΑΚΟΜΑ κι όταν η εφαρμογή είναι ΕΝΤΕΛΩΣ
    // κλειστή"): throttle ΜΟΝΟ για το push προς το widget (ίδιο 5-δευτερόλεπτο κατώφλι με το JS-side
    // throttle στο index.html/renderSteps) -- ΔΕΝ επηρεάζει καθόλου το πότε πιστώνεται ένα βήμα, μόνο πόσο
    // συχνά ξαναζωγραφίζεται το widget.
    private var lastNativeWidgetPushMs = 0L
    private val NATIVE_WIDGET_PUSH_MIN_INTERVAL_MS = 5000L
    // ΔΙΟΡΘΩΣΗ ΠΡΑΓΜΑΤΙΚΟΥ BUG ("το widget δεν συγχρονίζει πλέον με την εφαρμογή"): το KEY_DAILY_BASELINE_STEPS
    // (CLOSED_APP_PREFS) ενημερώνεται από το JS σε ΚΑΘΕ βήμα (saveTodayStepsLocalOnly -> saveDailyBaselineNative)
    // με το ΠΛΗΡΕΣ τρέχον σύνολο (dailyBaseline+steps) -- που ΗΔΗ περιλαμβάνει τα βήματα του τρέχοντος session.
    // Το pushWidgetUpdateFromNativeCredit() παρακάτω πρόσθετε ΕΠΙΠΛΕΟΝ το internalStepCount (το ΙΔΙΟ raw
    // πλήθος του session) πάνω σε αυτό -> διπλή μέτρηση όσο η εφαρμογή είναι ανοιχτή. Πριν προστεθεί το
    // "ΠΟΤΕ δεν μειώνει" guard στο widget cache, αυτό διορθωνόταν αθόρυβα σε ~5" από το επόμενο σωστό JS
    // push -- αλλά ΤΩΡΑ το guard "κλειδώνει" αυτή τη φουσκωμένη τιμή μόνιμα, μπλοκάροντας κάθε μετέπειτα
    // σωστό (μικρότερο) JS νούμερο. ΛΥΣΗ: κρατάμε "στιγμιότυπο" του internalStepCount ΤΗ ΣΤΙΓΜΗ που
    // αποθηκεύεται το baseline (βλ. saveDailyBaselineNative) -> το native push προσθέτει ΜΟΝΟ τη ΔΙΑΦΟΡΑ
    // (νέα βήματα) από εκείνο το στιγμιότυπο, ΠΟΤΕ ολόκληρο το internalStepCount. Μηδενίζεται μαζί με το
    // internalStepCount σε κάθε resetAlgorithmState() (νέο session/άνοιγμα εφαρμογής). ΚΑΜΙΑ επίδραση στο
    // God Mode/v1/v2 -- αμιγώς διόρθωση στον υπολογισμό του widget display cache.
    private var baselineSnapshotStepCount = 0L

    private val MIN_STEP_INTERVAL_MS = 300L
    // ΔΙΟΡΘΩΘΗΚΕ (μετά από πραγματικό test μόνο-περπατήματος): το 850ms ήταν πολύ στενό — αντιστοιχεί σε
    // ρυθμό πάνω από ~70 βήματα/λεπτό, οπότε ΟΠΟΙΟΔΗΠΟΤΕ πιο χαλαρό/αργό βήμα (πολύ συνηθισμένο,
    // ειδικά στην αρχή ενός περπατήματος) ξαναμηδένιζε την αναμονή για 3 συνεπή βήματα, προκαλώντας
    // ακριβώς το φαινόμενο "κάνω 10 βήματα, ακόμα δείχνει 0, μετά πηδάει ξαφνικά". Πλατύτερο όριο,
    // ΙΔΙΟ με αυτό που είχαμε ήδη δοκιμάσει/βαθμονομήσει νωρίτερα για το v2.
    private val MAX_STEP_INTERVAL_MS = 2000L
    private val REQUIRED_CONSECUTIVE_FOR_WALKING = 3
    // ΔΙΟΡΘΩΘΗΚΕ: ίδιο πνεύμα με το MAX_STEP_INTERVAL_MS παραπάνω — ευθυγραμμίστηκε με το v2.
    private val MAX_INTERVAL_RATIO_CHANGE = 1.8
    private val MAX_AMPLITUDE_COEFF_OF_VARIATION = 0.65
    private var pendingPeaks = mutableListOf<Triple<Long, Double, Double>>() // (χρόνος, ένταση, gyroPenalty)
    private var lastIntervalMs: Long = -1L
    private var isWalkingConfirmed = false

    // ============================================================================
    // FYTRA STEP ENGINE v2 — SHADOW MODE STATE
    // Τίποτα εδώ κάτω ΔΕΝ αγγίζει το internalStepCount / notifyListeners του v1.
    // ============================================================================
    private var v2InternalStepCount = 0L
    private var v2PendingPeaks = mutableListOf<Pair<Long, Double>>()
    private var v2LastIntervalMs: Long = -1L
    private var v2IsWalkingConfirmed = false
    private var v2Rising = false
    private var v2LastPeakTimeMs = 0L
    private var v2RejectLogCounter = 0L
    private var v2SessionStartTimeMs = 0L

    private var lastEventTimestampNs: Long = 0L
    private var estimatedSampleIntervalMs = 20.0
    private var v2RingBufferSize = 100

    private var v2SignalBuffer = DoubleArray(V2_MAX_BUFFER_SAMPLES)
    private var v2SignalBufferCount = 0
    private var v2SignalBufferHead = 0
    private var v2SamplesSinceAutocorr = 0
    private var v2LastPeriodicityScore = 0.0
    private var v2LastDominantPeriodMs = 0L

    // ΔΙΟΡΘΩΣΗ ΚΡΙΣΙΜΟΥ BUG (χαμένα βήματα με κλειστή εφαρμογή): το Capacitor εκτελεί τις κλήσεις του JS στη
    // σειρά, στο ΙΔΙΟ thread — το start() (που εγγράφει τον listener του step counter, ο οποίος γράφει
    // ΑΜΕΣΩΣ τη νέα τιμή στα SharedPreferences) έτρεχε ΠΡΙΝ το checkClosedAppSteps(). Έτσι η "παλιά" τιμή
    // είχε ήδη αντικατασταθεί όταν διαβαζόταν -> recoveredDelta ΠΑΝΤΑ 0. Εδώ "παγώνουμε" την τελευταία
    // αποθηκευμένη τιμή μέσα στο load(), ΠΡΙΝ μπορέσει να τρέξει οποιαδήποτε κλήση/listener. Μία χρήση.
    @Volatile private var frozenCaptured = false
    @Volatile private var frozenHas = false
    @Volatile private var frozenValue = 0f
    @Volatile private var frozenTs = 0L

    // ΝΕΟ (ΔΙΟΡΘΩΣΗ ΟΡΙΣΤΙΚΗ, όχι μόνο μετριασμός — bug "χάνονται οριστικά βήματα όταν το checkClosedAppSteps
    // κάνει timeout", π.χ. λόγω permission dialog): ΑΠΟΔΕΙΧΤΗΚΕ (βλ. σχόλιο στο checkClosedAppSteps() και στο
    // onSensorChanged/TYPE_STEP_COUNTER παρακάτω) ότι σε timeout, το checkClosedAppSteps() αφήνει ΣΚΟΠΙΜΑ
    // ανέπαφη την παλιά "πριν" τιμή (ώστε το επόμενο άνοιγμα να ξαναδοκιμάσει με το ΣΩΣΤΟ, πλήρες κενό) —
    // αλλά ο ξεχωριστός "διαγνωστικός" listener (πιο κάτω) έγραφε ΤΗΝ τρέχουσα τιμή ΑΣΧΕΤΑ, μόλις ξεκινούσε η
    // ζωντανή μέτρηση αμέσως μετά το timeout — διαγράφοντας ΟΡΙΣΤΙΚΑ την παλιά τιμή ΠΡΙΝ προλάβει ποτέ να
    // χρησιμοποιηθεί, χάνοντας έτσι το ανεκτίμητο "κενό" για πάντα. Αυτή η σημαία είναι το "κλείδωμα": όσο
    // είναι true, ο διαγνωστικός listener ΔΕΝ γράφει στο KEY_LAST_RAW_STEP_COUNTER/_TS. Γίνεται true ΑΚΡΙΒΩΣ
    // πριν το checkClosedAppSteps() εγγράψει τον δικό του listener, και false ΜΟΝΟ όταν αυτό ΠΕΤΥΧΑΙΝΕΙ (αφού
    // έχει ήδη γράψει ο ίδιος τη νέα τιμή). Σε timeout ΠΑΡΑΜΕΝΕΙ true σκόπιμα -- το επόμενο άνοιγμα της
    // εφαρμογής ξεκινά με ΝΕΟ instance αυτής της κλάσης (άρα η σημαία ξεκινά πάντα από false σε κάθε νέο
    // άνοιγμα), δίνοντας στο checkClosedAppSteps() μια καθαρή νέα ευκαιρία με την ΙΔΙΑ, ανέπαφη παλιά τιμή.
    // ΔΕΝ αγγίζει καθόλου το God Mode/v1/v2 filter -- αφορά αποκλειστικά αυτό το ήδη απομονωμένο,
    // διαγνωστικό side-channel (TYPE_STEP_COUNTER) που δεν έχει καμία σχέση με τον πραγματικό αλγόριθμο
    // μέτρησης βημάτων (TYPE_LINEAR_ACCELERATION/TYPE_ACCELEROMETER).
    @Volatile private var checkClosedAppStepsPending = false

    override fun load() {
        try {
            val fp = context.getSharedPreferences(CLOSED_APP_PREFS_NAME, android.content.Context.MODE_PRIVATE)
            frozenHas = fp.contains(KEY_LAST_RAW_STEP_COUNTER)
            frozenValue = fp.getFloat(KEY_LAST_RAW_STEP_COUNTER, 0f)
            frozenTs = fp.getLong(KEY_LAST_RAW_STEP_COUNTER_TS, 0L)
            frozenCaptured = true
        } catch (e: Exception) { frozenCaptured = false }
        Log.d(TAG, "load() ΞΕΚΙΝΗΣΕ")
        try {
            sensorManager = context.getSystemService(android.content.Context.SENSOR_SERVICE) as SensorManager
            stepCounterSensor = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
            stepDetectorSensor = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
            linearAccelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
            rawAccelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            osGravitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
            gyroSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            hasGyroscope = gyroSensor != null
            // ΝΕΟ: το βαρόμετρο περνάει τώρα από "μόνο έλεγχος" σε "αποθηκεύεται για πραγματική χρήση"
            // ως shadow/διαγνωστικός επιβεβαιωτής ομάδων βημάτων.
            barometerSensor = sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE)
            hasBarometer = barometerSensor != null
            Log.d(TAG, "load() ΤΕΛΕΙΩΣΕ. stepCounterSensor=" + stepCounterSensor + " stepDetectorSensor=" + stepDetectorSensor +
                " linearAccelSensor=" + linearAccelSensor + " rawAccelSensor=" + rawAccelSensor +
                " [v2] osGravitySensor=" + osGravitySensor + " gyroSensor=" + gyroSensor +
                " [BAROMETER] barometerSensor=" + barometerSensor)
        } catch (e: Exception) {
            loadError = e.javaClass.simpleName + ": " + e.message
            Log.d(TAG, "load() ΕΣΚΑΣΕ: " + loadError)
        }
        // ΝΕΟ (Σενάριο Γ): προγραμματίζει το μεσονύκτιο "στιγμιότυπο" σε ΚΑΘΕ άνοιγμα της εφαρμογής —
        // idempotent (βλ. σχόλιο στη scheduleMidnightSnapshotAlarm), απλά εξασφαλίζει ότι το alarm θα
        // υπάρχει πάντα προγραμματισμένο έστω και μία φορά η εφαρμογή ανοίξει. Ξεχωριστή try/catch ώστε
        // ένα τυχόν πρόβλημα εδώ να ΜΗΝ επηρεάσει καθόλου την υπόλοιπη load()/το God Mode.
        try {
            scheduleMidnightSnapshotAlarm(context)
            scheduleHourlySampleAlarm(context)
            scheduleMidnightWidgetRolloverAlarm(context)
        } catch (e: Exception) {
            Log.d(TAG, "load(): scheduleMidnightSnapshotAlarm ΕΣΚΑΣΕ: " + e.message)
        }
    }

    // ΝΕΟ (Σενάριο Γ): επιστρέφει στο JS όλα τα αποθηκευμένα μεσονύκτια "στιγμιότυπα" (ανά ημερομηνία) —
    // το JS τα χρησιμοποιεί για να υπολογίσει το ΑΚΡΙΒΕΣ πλήθος βημάτων ΚΑΘΕ ημέρας (διαφορά ανάμεσα σε
    // δύο συνεχόμενα στιγμιότυπα), αντί να πιστώνει τυφλά ένα ενιαίο άθροισμα. ΔΕΝ αγγίζει/διαβάζει τίποτα
    // από το God Mode/v1/v2 — μόνο τα δικά του, ξεχωριστά κλειδιά.
    @PluginMethod
    fun getDailyStepSnapshots(call: PluginCall) {
        try {
            val prefs = context.getSharedPreferences(DAILY_SNAPSHOT_PREFS_NAME, android.content.Context.MODE_PRIVATE)
            val snapshots = JSObject()
            for ((k, v) in prefs.all) {
                if (k.startsWith(DAILY_SNAPSHOT_KEY_PREFIX) && v is Float) {
                    val dateKey = k.substring(DAILY_SNAPSHOT_KEY_PREFIX.length)
                    snapshots.put(dateKey, v.toDouble())
                }
            }
            // ΝΕΟ: συμπλήρωση ΜΟΝΟ των ημερών που λείπουν, από τα ωριαία δείγματα (ποτέ δεν αντικαθιστά υπάρχον).
            // ΔΙΟΡΘΩΣΗ ΚΡΙΣΙΜΟΥ BUG (17/11, εντοπίστηκε από ανάλυση logs — "5000+ βήματα πιστώθηκαν σε ΛΑΘΟΣ
            // μέρα ενώ ο χρήστης δεν είχε ανοίξει την εφαρμογή 2-3 μέρες"): αυτές οι συμπληρωμένες τιμές είναι
            // ΕΚΤΙΜΗΣΕΙΣ (γραμμική παρεμβολή ανάμεσα σε σποραδικά ωριαία δείγματα), ΟΧΙ πραγματικά μεσονύκτια
            // στιγμιότυπα. Μέχρι τώρα μπαίνανε στο ΙΔΙΟ αντικείμενο "snapshots" με τα πραγματικά, χωρίς καμία
            // ένδειξη διαφοράς — κι έτσι ο κώδικας στο index.html (todayHandledPrecisely) τις εμπιστευόταν σαν
            // να ήταν ακριβείς, μεταφέροντας ολόκληρο το σφάλμα της εκτίμησης στη "σήμερα". Τώρα καταγράφουμε
            // ΞΕΧΩΡΙΣΤΑ ποια κλειδιά-ημερομηνίες είναι εκτιμημένα (estimatedDates), ώστε η JS πλευρά να μπορεί
            // να αρνηθεί να τα χρησιμοποιήσει ως "ακριβές όριο" και να παραπέμψει σωστά στον σταθμισμένο
            // διαμοιρασμό (hardware_delta_weighted_split) αντί να τα εμπιστευτεί τυφλά.
            val estimatedDates = JSArray()
            try {
                val samples = readHourlySamples(context)
                if (samples.size >= 2) {
                    val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                    val cal = java.util.Calendar.getInstance()
                    cal.set(java.util.Calendar.HOUR_OF_DAY, 0); cal.set(java.util.Calendar.MINUTE, 0)
                    cal.set(java.util.Calendar.SECOND, 0); cal.set(java.util.Calendar.MILLISECOND, 0)
                    var added = 0
                    for (back in 0 until 14) {
                        val midMs = cal.timeInMillis            // μεσάνυχτα που ΞΕΚΙΝΑ η "σήμερα-back" = τέλος της προηγούμενης
                        cal.add(java.util.Calendar.DAY_OF_YEAR, -1)
                        val dayKey = fmt.format(cal.time)       // η μέρα που ΤΕΛΕΙΩΝΕΙ σε αυτό το μεσονύκτιο
                        if (snapshots.has(dayKey)) continue
                        val v = counterValueAt(samples, midMs) ?: continue
                        snapshots.put(dayKey, v.toDouble()); added++
                        estimatedDates.put(dayKey) // ΝΕΟ: σημαδεύουμε ρητά ότι ΑΥΤΟ είναι εκτίμηση, όχι πραγματικό στιγμιότυπο
                    }
                    if (added > 0) Log.d(TAG, "getDailyStepSnapshots: συμπληρώθηκαν $added μέρες από ωριαία δείγματα (ΕΚΤΙΜΗΣΗ, όχι ακριβές στιγμιότυπο)")
                }
            } catch (e: Exception) { Log.d(TAG, "getDailyStepSnapshots: ωριαία συμπλήρωση απέτυχε (μη κρίσιμο): " + e.message) }
            try {
                Log.d(TAG, "getDailyStepSnapshots: αποθηκευμένα στιγμιότυπα = " + snapshots.toString())
                // ΝΕΟ (διαγνωστικό): τα ωριαία δείγματα του μετρητή του κινητού (ώρα=τιμή) -> σύγκριση ανά ώρα με τα βήματα του God Mode
                try {
                    val hf = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US)
                    val hs = readHourlySamples(context).takeLast(40).joinToString(" | ") { hf.format(java.util.Date(it.first)) + "=" + it.second.toInt() }
                    Log.d(TAG, "HOURLY_SAMPLES: " + hs)
                } catch (e: Exception) {}
                val diag = prefs.getString("diagLog", "") ?: ""
                for (ln in diag.split("\n")) { if (ln.isNotBlank()) Log.d(TAG, "MIDNIGHT_DIAG: " + ln) }
            } catch (e: Exception) {}
            val ret = JSObject()
            ret.put("snapshots", snapshots)
            ret.put("estimatedDates", estimatedDates) // ΝΕΟ: λίστα ημερομηνιών-κλειδιών στο "snapshots" που είναι ΕΚΤΙΜΗΣΗ (παρεμβολή), όχι πραγματικό μεσονύκτιο στιγμιότυπο
            call.resolve(ret)
        } catch (e: Exception) {
            call.reject("getDailyStepSnapshots crashed: " + e.javaClass.simpleName + ": " + e.message)
        }
    }

    @PluginMethod
    fun requestStepPermissions(call: PluginCall) {
        Log.d(TAG, "requestStepPermissions() ΚΛΗΘΗΚΕ")
        try {
            if (loadError != null) { Log.d(TAG, "requestStepPermissions: loadError υπάρχει, reject"); call.reject("load() failed: " + loadError); return }
            val already = ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED
            Log.d(TAG, "requestStepPermissions: already granted = " + already)
            if (already) {
                val ret = JSObject(); ret.put("granted", true); call.resolve(ret)
                Log.d(TAG, "requestStepPermissions: resolve(granted=true) ΕΓΙΝΕ")
            } else {
                Log.d(TAG, "requestStepPermissions: καλώ requestPermissionForAlias")
                requestPermissionForAlias("activity", call, "permissionCallback")
            }
        } catch (e: Exception) {
            Log.d(TAG, "requestStepPermissions ΕΣΚΑΣΕ: " + e.message)
            call.reject("requestStepPermissions crashed: " + e.javaClass.simpleName + ": " + e.message)
        }
    }

    @PermissionCallback
    private fun permissionCallback(call: PluginCall) {
        Log.d(TAG, "permissionCallback() ΚΛΗΘΗΚΕ")
        try {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) ==
                PackageManager.PERMISSION_GRANTED
            val ret = JSObject(); ret.put("granted", granted); call.resolve(ret)
            Log.d(TAG, "permissionCallback: resolve(granted=" + granted + ") ΕΓΙΝΕ")
        } catch (e: Exception) {
            Log.d(TAG, "permissionCallback ΕΣΚΑΣΕ: " + e.message)
            call.reject("permissionCallback crashed: " + e.javaClass.simpleName + ": " + e.message)
        }
    }

    // ΝΕΟ: εντελώς ξεχωριστό permission flow, ΜΟΝΟ για τη μόνιμη ειδοποίηση του Foreground Service
    // (Android 13+ απαιτεί ρητή runtime άδεια POST_NOTIFICATIONS, το να το δηλώσουμε μόνο στο manifest
    // δεν αρκεί). Καμία σχέση/επίδραση με το requestStepPermissions()/ACTIVITY_RECOGNITION παραπάνω ή
    // με το God Mode/v1/v2 filter — αμιγώς για να φαίνεται η ειδοποίηση στον χρήστη.
    @PluginMethod
    fun requestNotificationPermission(call: PluginCall) {
        Log.d(TAG, "requestNotificationPermission() ΚΛΗΘΗΚΕ")
        try {
            if (android.os.Build.VERSION.SDK_INT < 33) {
                // Πριν το Android 13 δεν υπάρχει καν αυτό το permission — οι ειδοποιήσεις δουλεύουν κανονικά χωρίς αυτό.
                val ret = JSObject(); ret.put("granted", true); call.resolve(ret)
                return
            }
            val already = ContextCompat.checkSelfPermission(context, "android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED
            if (already) {
                val ret = JSObject(); ret.put("granted", true); call.resolve(ret)
            } else {
                requestPermissionForAlias("notifications", call, "notificationPermissionCallback")
            }
        } catch (e: Exception) {
            Log.d(TAG, "requestNotificationPermission ΕΣΚΑΣΕ: " + e.message)
            call.reject("requestNotificationPermission crashed: " + e.javaClass.simpleName + ": " + e.message)
        }
    }

    @PermissionCallback
    private fun notificationPermissionCallback(call: PluginCall) {
        Log.d(TAG, "notificationPermissionCallback() ΚΛΗΘΗΚΕ")
        try {
            val granted = if (android.os.Build.VERSION.SDK_INT < 33) true else
                ContextCompat.checkSelfPermission(context, "android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED
            val ret = JSObject(); ret.put("granted", granted); call.resolve(ret)
        } catch (e: Exception) {
            Log.d(TAG, "notificationPermissionCallback ΕΣΚΑΣΕ: " + e.message)
            call.reject("notificationPermissionCallback crashed: " + e.javaClass.simpleName + ": " + e.message)
        }
    }

    // ΝΕΟ: συνδυαστικό permission request — ζητάει ΚΑΙ τα δύο (Φυσική δραστηριότητα + Ειδοποιήσεις) ΣΕ ΜΙΑ
    // ενιαία κλήση, ώστε το Android να τα εμφανίσει σαν μία ροή αντί για δύο ξεχωριστά, διαδοχικά dialogs.
    // Οι παλιές, ξεχωριστές μέθοδοι requestStepPermissions()/requestNotificationPermission() παραμένουν
    // ΑΝΕΝΕΡΓΕΣ αλλά άθικτες παραπάνω — δεν καλούνται πια από το κανονικό flow, ασφαλές να μείνουν εκεί.
    // Καμία επίδραση στο God Mode/v1/v2 filter.
    @PluginMethod
    fun requestAllStepPermissions(call: PluginCall) {
        Log.d(TAG, "requestAllStepPermissions() ΚΛΗΘΗΚΕ")
        try {
            val activityGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED
            val notificationsGranted = if (android.os.Build.VERSION.SDK_INT < 33) true else
                ContextCompat.checkSelfPermission(context, "android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED
            if (activityGranted && notificationsGranted) {
                val ret = JSObject(); ret.put("granted", true); ret.put("activityGranted", true); ret.put("notificationsGranted", true)
                call.resolve(ret)
                return
            }
            requestPermissionForAliases(arrayOf("activity", "notifications"), call, "combinedPermissionCallback")
        } catch (e: Exception) {
            Log.d(TAG, "requestAllStepPermissions ΕΣΚΑΣΕ: " + e.message)
            call.reject("requestAllStepPermissions crashed: " + e.javaClass.simpleName + ": " + e.message)
        }
    }

    @PermissionCallback
    private fun combinedPermissionCallback(call: PluginCall) {
        Log.d(TAG, "combinedPermissionCallback() ΚΛΗΘΗΚΕ")
        try {
            val activityGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED
            val notificationsGranted = if (android.os.Build.VERSION.SDK_INT < 33) true else
                ContextCompat.checkSelfPermission(context, "android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED
            val ret = JSObject()
            // ΣΗΜΑΝΤΙΚΟ: "granted" (βασικό flag που κοιτάει το JS) αντιστοιχεί ΜΟΝΟ στο activity/βήματα —
            // ένας χρήστης που αρνείται τις ειδοποιήσεις αλλά επιτρέπει τη φυσική δραστηριότητα πρέπει να
            // συνεχίσει να μετράει κανονικά (η ειδοποίηση είναι δευτερεύουσα, ΠΟΤΕ μπλοκάρει τη μέτρηση).
            ret.put("granted", activityGranted)
            ret.put("activityGranted", activityGranted)
            ret.put("notificationsGranted", notificationsGranted)
            call.resolve(ret)
        } catch (e: Exception) {
            Log.d(TAG, "combinedPermissionCallback ΕΣΚΑΣΕ: " + e.message)
            call.reject("combinedPermissionCallback crashed: " + e.javaClass.simpleName + ": " + e.message)
        }
    }

    @PluginMethod
    fun start(call: PluginCall) {
        Log.d(TAG, "start() ΚΛΗΘΗΚΕ")
        try {
            if (loadError != null) { Log.d(TAG, "start: loadError υπάρχει, reject"); call.reject("load() failed: " + loadError); return }
            if (linearAccelSensor == null && rawAccelSensor == null) {
                Log.d(TAG, "start: ΔΕΝ υπάρχει κανένας επιταχυνσιόμετρος στη συσκευή, reject")
                call.reject("No accelerometer available on this device")
                return
            }

            // ΔΙΟΡΘΩΣΗ ΚΡΙΣΙΜΟΥ BUG: απεγγράφουμε ΠΛΗΡΩΣ οποιοδήποτε προηγούμενο, "ορφανό" αντίγραφο
            // αυτού του plugin (βλ. πλήρες σχόλιο στο activeInstance στο companion object παραπάνω) ΠΡΙΝ
            // κάνουμε οτιδήποτε άλλο. Το unregisterListener(listener) χωρίς συγκεκριμένο sensor απεγγράφει
            // ΑΥΤΟΜΑΤΑ ΟΛΟΥΣ τους αισθητήρες που είχε εκείνο το αντίγραφο (accel, gravity, gyro, βαρόμετρο,
            // step counter/detector) σε ΜΙΑ κίνηση. Καμία επίδραση στη λογική μέτρησης του ΤΡΕΧΟΝΤΟΣ
            // αντιγράφου — μόνο εξαφανίζει τυχόν παλιά, ξεχασμένα αντίγραφα που έτρεχαν παράλληλα.
            val previousActive = activeInstance
            if (previousActive != null && previousActive !== this) {
                try {
                    previousActive.sensorManager.unregisterListener(previousActive)
                    previousActive.sensorThread?.quitSafely()
                    previousActive.v2AuxSensorThread?.quitSafely()
                    Log.d(TAG, "start: απεγγράφηκε πλήρως ένα προηγούμενο, 'ορφανό' αντίγραφο του plugin")
                } catch (e: Exception) {
                    Log.d(TAG, "start: σφάλμα καθαρισμού προηγούμενου αντιγράφου (μη κρίσιμο): " + e.message)
                }
            }
            activeInstance = this

            resetAlgorithmState()

            if (sensorThread == null) {
                sensorThread = HandlerThread("FytraStepSensorThread").also { it.start() }
                sensorHandler = Handler(sensorThread!!.looper)
            }

            usingLinearAccel = rawAccelSensor == null && linearAccelSensor != null
            usingVerticalProjection = rawAccelSensor != null
            val chosenAccelSensor = if (rawAccelSensor != null) rawAccelSensor else linearAccelSensor
            Log.d(TAG, "start: επιλεγμένος αισθητήρας κίνησης = " + (if (usingVerticalProjection) "TYPE_ACCELEROMETER (κατακόρυφη προβολή)" else "TYPE_LINEAR_ACCELERATION (μέτρο, fallback)"))

            val accelRegistered = sensorManager.registerListener(this, chosenAccelSensor, SensorManager.SENSOR_DELAY_GAME, sensorHandler)
            Log.d(TAG, "start: registerListener (accelerometer αλγόριθμος) = " + accelRegistered)

            // ΝΕΟ (v2 μόνο, δεν επηρεάζει το v1): gravity/gyroscope σε ΔΙΚΟ ΤΟΥΣ, ξεχωριστό background thread
            // — ΔΙΟΡΘΩΘΗΚΕ: πριν μοιράζονταν το ΙΔΙΟ thread με τον επιταχυνσιόμετρο, κάτι που θα μπορούσε
            // θεωρητικά να εισάγει μικρές καθυστερήσεις χρονισμού στο ΠΑΡΑΓΩΓΙΚΟ v1 μονοπάτι. Τώρα το
            // thread του επιταχυνσιόμετρου είναι πλήρως απομονωμένο, ΑΚΡΙΒΩΣ όπως πριν την προσθήκη του v2.
            if (v2AuxSensorThread == null) {
                v2AuxSensorThread = HandlerThread("FytraV2AuxSensorThread").also { it.start() }
                v2AuxSensorHandler = Handler(v2AuxSensorThread!!.looper)
            }
            osGravityAvailable = false
            osGravitySensor?.let {
                val ok = sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME, v2AuxSensorHandler)
                Log.d(TAG, "start: registerListener (v2 gravity sensor, ξεχωριστό thread) = " + ok)
            }
            if (hasGyroscope) {
                val ok = sensorManager.registerListener(this, gyroSensor, SensorManager.SENSOR_DELAY_GAME, v2AuxSensorHandler)
                Log.d(TAG, "start: registerListener (v2 gyroscope, ξεχωριστό thread) = " + ok)
            }
            // ΝΕΟ: το βαρόμετρο αλλάζει πολύ αργά (κατάλληλο ~5Hz, ίδιο πνεύμα με gravity/gyroscope) —
            // ξεχωριστό thread, ίδια πολιτική.
            if (hasBarometer) {
                barometerHistory.clear()
                val ok = sensorManager.registerListener(this, barometerSensor, SensorManager.SENSOR_DELAY_NORMAL, v2AuxSensorHandler)
                Log.d(TAG, "start: registerListener (v2 βαρόμετρο, ξεχωριστό thread) = " + ok)
            }

            val mainHandler = Handler(Looper.getMainLooper())
            var counterRegistered = false
            stepCounterSensor?.let {
                counterRegistered = sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST, mainHandler)
                Log.d(TAG, "start: registerListener (Samsung step counter, μόνο διαγνωστικά) = " + counterRegistered)
            }
            var detectorRegistered = false
            stepDetectorSensor?.let {
                detectorRegistered = sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST, mainHandler)
                Log.d(TAG, "start: registerListener (Samsung step detector, μόνο διαγνωστικά) = " + detectorRegistered)
            }

            val ret = JSObject()
            ret.put("counterRegistered", accelRegistered)
            ret.put("detectorAvailable", true)
            ret.put("detectorRegistered", accelRegistered)
            ret.put("counterSensorName", "FYTRA native βηματόμετρο (" + (if (usingLinearAccel) "linear accelerometer" else "raw accelerometer") + ")")
            ret.put("counterSensorVendor", chosenAccelSensor?.vendor ?: "?")

            // ΝΕΟ: ξεκινάμε το ξεχωριστό Foreground Service (βλ. FytraStepForegroundService.kt) ΜΟΝΟ
            // για να εμφανίσουμε τη μόνιμη ειδοποίηση που εμποδίζει το Android να σκοτώσει τη διεργασία
            // όσο η εφαρμογή είναι στο παρασκήνιο. ΔΕΝ αγγίζει, ΔΕΝ ξαναρχίζει και ΔΕΝ επηρεάζει με
            // ΚΑΝΕΝΑΝ τρόπο τους αισθητήρες/αλγόριθμο μέτρησης που μόλις registerήθηκαν παραπάνω — αυτοί
            // συνεχίζουν να τρέχουν ακριβώς όπως πριν, μέσα σε αυτό το ίδιο plugin.
            try {
                ContextCompat.startForegroundService(context, Intent(context, FytraStepForegroundService::class.java))
                Log.d(TAG, "start: FytraStepForegroundService εκκινήθηκε (μόνιμη ειδοποίηση background)")
            } catch (e: Exception) {
                Log.d(TAG, "start: ΔΕΝ ξεκίνησε το FytraStepForegroundService (μη κρίσιμο, η μέτρηση συνεχίζει κανονικά): " + e.message)
            }

            call.resolve(ret)
            Log.d(TAG, "start: call.resolve() ΕΓΙΝΕ. [v2 shadow ενεργό: hasGravitySensor=" + (osGravitySensor != null) + " hasGyroscope=" + hasGyroscope + "]")
        } catch (e: Exception) {
            Log.d(TAG, "start ΕΣΚΑΣΕ: " + e.message)
            call.reject("start crashed: " + e.javaClass.simpleName + ": " + e.message)
        }
    }

    private fun resetAlgorithmState() {
        gravity = FloatArray(3)
        gravityInit = false
        vSmooth = 0.0
        vSmoothInit = false
        trendSlow = 0.0
        trendInit = false
        lastSampleSign = 0
        lastRisingZeroCrossMs = System.currentTimeMillis()
        lowPassMag = 0.0
        lowPassInit = false
        ampEstimate = 1.2
        rising = false
        lastPeakTimeMs = 0L
        internalStepCount = 0L
        // ΝΕΟ (διόρθωση διπλής μέτρησης widget, βλ. πλήρες σχόλιο στη δήλωση baselineSnapshotStepCount
        // παραπάνω): μηδενίζεται ΜΑΖΙ με το internalStepCount σε κάθε νέο session/άνοιγμα εφαρμογής.
        baselineSnapshotStepCount = 0L
        algoEventCount = 0L
        pendingPeaks = mutableListOf()
        lastIntervalMs = -1L
        isWalkingConfirmed = false
        consecutiveMisses = 0

        v2InternalStepCount = 0L
        v2PendingPeaks = mutableListOf()
        v2LastIntervalMs = -1L
        v2IsWalkingConfirmed = false
        v2Rising = false
        v2LastPeakTimeMs = 0L
        v2RejectLogCounter = 0L
        barometerHistory.clear()
        recentGyroPenalties.clear()
        recentAmplitudes.clear()
        recentHorizontalForGodMode.clear()
        lastHorizontalRatio = 0.0
        lastGyroPeakTimeMs = 0L
        gyroRisingForPeak = false
        recentPhaseMatches.clear()
        lastPeakDirection = null
        recentDirectionSimilarities.clear()
        lastVerticalityRatio = 1.0
        recentVerticalityRatios.clear()
        gravityHistory.clear()
        slowGravityInit = false
        recentHorizontalRatios.clear()
        recentAmplitudesForConsistency.clear()
        interStepEnergySum = 0.0
        interStepSampleCount = 0
        v2SessionStartTimeMs = System.currentTimeMillis()
        osGravity = FloatArray(3)
        osGravityAvailable = false
        gyroBaselineRms = 0.02
        latestGyroRms = 0.0
        lastEventTimestampNs = 0L
        estimatedSampleIntervalMs = 20.0
        v2RingBufferSize = 100
        v2SignalBuffer = DoubleArray(V2_MAX_BUFFER_SAMPLES)
        v2SignalBufferCount = 0
        v2SignalBufferHead = 0
        v2SamplesSinceAutocorr = 0
        v2LastPeriodicityScore = 0.0
        v2LastDominantPeriodMs = 0L
    }

    @PluginMethod
    fun stop(call: PluginCall) {
        try {
            sensorManager.unregisterListener(this)
            sensorThread?.quitSafely()
            sensorThread = null
            sensorHandler = null
            v2AuxSensorThread?.quitSafely()
            v2AuxSensorThread = null
            v2AuxSensorHandler = null
            // ΝΕΟ: σταματάμε το Foreground Service (μόνιμη ειδοποίηση) μαζί με τη μέτρηση — συμμετρικό
            // με την εκκίνησή του στο start(). Δεν αγγίζει καθόλου τη λογική μέτρησης παραπάνω.
            try {
                context.stopService(Intent(context, FytraStepForegroundService::class.java))
                Log.d(TAG, "stop: FytraStepForegroundService σταμάτησε")
            } catch (e: Exception) {
                Log.d(TAG, "stop: σφάλμα σταματήματος FytraStepForegroundService (μη κρίσιμο): " + e.message)
            }
            call.resolve()
        } catch (e: Exception) {
            call.reject("stop crashed: " + e.javaClass.simpleName + ": " + e.message)
        }
    }

    @PluginMethod
    fun getDebugLogs(call: PluginCall) {
        try {
            val process = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-t", "6000"))
            val allLines = process.inputStream.bufferedReader().readText()
            val tagPattern = Regex("""\b(FytraDebug|AndroidRuntime|System\.err)\b""")
            val capacitorTagPattern = Regex("""\bCapacitor\s*:""")
            val relevant = allLines.lines().filter { line ->
                tagPattern.containsMatchIn(line) || capacitorTagPattern.containsMatchIn(line)
            }.joinToString("\n")
            val ret = JSObject()
            ret.put("logs", if (relevant.isNotBlank()) relevant else "(δεν βρέθηκαν σχετικές γραμμές μέσα στα τελευταία logs)\n\n--- ΟΛΑ τα logs (τελευταίες γραμμές) ---\n" + allLines.takeLast(3000))
            call.resolve(ret)
        } catch (e: Exception) {
            call.reject("getDebugLogs crashed: " + e.javaClass.simpleName + ": " + e.message)
        }
    }

    // ΝΕΟ (v2): on-demand σύγκριση legacy/v2, χωρίς τον θόρυβο όλων των υπόλοιπων logs.
    @PluginMethod
    fun getShadowComparison(call: PluginCall) {
        val ret = JSObject()
        ret.put("legacySteps", internalStepCount.toDouble())
        ret.put("v2Steps", v2InternalStepCount.toDouble())
        ret.put("estimatedHz", if (estimatedSampleIntervalMs > 0) 1000.0 / estimatedSampleIntervalMs else 0.0)
        ret.put("periodicityScore", v2LastPeriodicityScore)
        ret.put("dominantPeriodMs", v2LastDominantPeriodMs.toDouble())
        ret.put("gyroRms", latestGyroRms)
        ret.put("hasGyroscope", hasGyroscope)
        ret.put("hasGravitySensor", osGravitySensor != null)
        call.resolve(ret)
    }

    // ΝΕΟ (Σενάριο Β — καταγραφή βημάτων όσο η εφαρμογή είναι ΕΝΤΕΛΩΣ κλειστή):
    // ==========================================================================================
    // ΑΠΑΡΑΒΑΤΟΣ ΟΡΟΣ: αυτή η μέθοδος είναι 100% απομονωμένη από το God Mode/v1/v2 filter.
    // - Χρησιμοποιεί το ΔΙΚΟ ΤΗΣ, ανώνυμο SensorEventListener (όχι το "this"), άρα ΔΕΝ περνάει ΠΟΤΕ
    //   μέσα από το κεντρικό override fun onSensorChanged(event) που επεξεργάζεται τον επιταχυνσιόμετρο.
    // - ΔΕΝ καλεί resetAlgorithmState(), ΔΕΝ αγγίζει καμία μεταβλητή/σταθερά του God Mode/v1/v2.
    // - Καλείται ΜΟΝΟ μία φορά, στο άνοιγμα της εφαρμογής, ΠΡΙΝ ξεκινήσει η ζωντανή μέτρηση (start()).
    //
    // ΛΟΓΙΚΗ: ο Android hardware step counter (TYPE_STEP_COUNTER) μετράει ΜΟΝΟΣ ΤΟΥ, συνεχώς, μέσα στο
    // chip της συσκευής — ΑΚΟΜΑ και όταν η εφαρμογή είναι εντελώς κλειστή. Συγκρίνουμε την τρέχουσα τιμή
    // του με την τελευταία τιμή που είχαμε αποθηκεύσει (μέσω του onSensorChanged/TYPE_STEP_COUNTER
    // παραπάνω, που τρέχει ΜΟΝΟ όσο η εφαρμογή είναι ζωντανή) για να υπολογίσουμε πόσα βήματα έγιναν στο
    // "κενό" όσο ήταν κλειστή. Αν η νέα τιμή είναι ΜΙΚΡΟΤΕΡΗ από την αποθηκευμένη, σημαίνει ότι έγινε
    // επανεκκίνηση της συσκευής (ο μετρητής μηδενίζεται σε κάθε restart) — σε αυτή την περίπτωση ΔΕΝ
    // μπορούμε να ανακτήσουμε τα ενδιάμεσα βήματα, οπότε επιστρέφουμε delta=0 (ΠΟΤΕ αρνητικό/λάθος νούμερο).
    // ==========================================================================================
    @PluginMethod
    fun checkClosedAppSteps(call: PluginCall) {
        // ΝΕΟ: δηλωμένο ΕΞΩ από το try/catch της συνάρτησης, ώστε να είναι ορατό και στο τελικό catch
        // (για ασφαλή απελευθέρωση ό,τι και να γίνει) — καθαρά θέμα εμβέλειας μεταβλητής Kotlin, καμία
        // επίδραση σε λογική υπολογισμού.
        var wakeLock: android.os.PowerManager.WakeLock? = null
        try {
            if (loadError != null) { call.reject("load() failed: " + loadError); return }
            val counterSensor = stepCounterSensor
            if (counterSensor == null) {
                val ret = JSObject(); ret.put("available", false); ret.put("delta", 0); call.resolve(ret)
                return
            }
            // ΝΕΟ / ΔΙΟΡΘΩΣΗ: ο TYPE_STEP_COUNTER αισθητήρας σε πολλές συσκευές (ειδικά Samsung) ΔΕΝ
            // στέλνει καμία τιμή μέχρι να γίνει το επόμενο πραγματικό βήμα — μπορεί να μην απαντήσει ΠΟΤΕ
            // αν ο χρήστης δεν περπατήσει αμέσως. Χωρίς timeout, αυτό μπλόκαρε ΟΛΟΚΛΗΡΗ την εκκίνηση της
            // ζωντανής μέτρησης (God Mode) στο JS layer, αφού εκεί γινόταν await σε αυτό ΠΡΙΝ το
            // ensureStepTrackingStarted(). Με resolved=false guard + Handler timeout (2.5s) εξασφαλίζουμε
            // ότι αυτό το PluginCall ΠΑΝΤΑ απαντάει, ό,τι κι αν γίνει με τον αισθητήρα — καμία επίδραση στο
            // God Mode/v1/v2, απλά διασφαλίζουμε ότι δεν κολλάει τίποτα.
            // ΔΙΟΡΘΩΣΗ ΚΡΙΣΙΜΟΥ BUG (πάντα delta=0): πριν, η "παλιά" αποθηκευμένη τιμή διαβαζόταν ΜΕΣΑ στο
            // callback, ΑΦΟΥ είχε ήδη φτάσει το νέο sensor event. Επειδή το start() έχει ΞΕΧΩΡΙΣΤΟ, μόνιμο
            // listener στον ΙΔΙΟ αισθητήρα που ενημερώνει την ΙΔΙΑ αποθηκευμένη τιμή σε ΚΑΘΕ event (χωρίς
            // εγγύηση σειράς εκτέλεσης από το Android ανάμεσα στους δύο listeners), αν εκείνο πρόλαβε πρώτο,
            // η "παλιά" τιμή είχε ήδη αντικατασταθεί με τη "νέα" ΠΡΙΝ προλάβουμε να τη διαβάσουμε — άρα η
            // διαφορά έβγαινε ΠΑΝΤΑ 0, ό,τι κι αν είχε γίνει όσο η εφαρμογή ήταν κλειστή. Τώρα διαβάζουμε
            // την παλιά τιμή ΕΔΩ, ΠΡΙΝ εγγραφούμε καθόλου listener — γι' αυτό είναι εγγυημένα "παγωμένη"
            // στην τιμή από πριν, ανεξάρτητα από το τι θα κάνει ο άλλος listener μετά.
            val prefs = context.getSharedPreferences(CLOSED_APP_PREFS_NAME, android.content.Context.MODE_PRIVATE)
            // ΝΕΟ: αν υπάρχει "παγωμένη" τιμή από το load() (πριν από κάθε listener), χρησιμοποιείται ΑΥΤΗ (μία φορά).
            val useFrozen = frozenCaptured
            frozenCaptured = false
            val hasStoredBefore = if (useFrozen) frozenHas else prefs.contains(KEY_LAST_RAW_STEP_COUNTER)
            val storedValueBefore = if (useFrozen) frozenValue else prefs.getFloat(KEY_LAST_RAW_STEP_COUNTER, 0f)
            // ΝΕΟ: πότε ακριβώς καταγράφηκε η "παγωμένη" τιμή παραπάνω — ίδια λογική/χρονισμός ασφαλείας με
            // το storedValueBefore από πάνω (διαβάζεται ΕΔΩ, πριν εγγραφεί οποιοσδήποτε listener).
            val storedTsBefore = if (useFrozen) frozenTs else prefs.getLong(KEY_LAST_RAW_STEP_COUNTER_TS, 0L)
            val resolved = java.util.concurrent.atomic.AtomicBoolean(false)
            val timeoutHandler = android.os.Handler(android.os.Looper.getMainLooper())
            // ΝΕΟ (ΜΟΝΟ ενίσχυση αξιοπιστίας αυτού του ΣΥΓΚΕΚΡΙΜΕΝΟΥ one-shot listener — ίδιο τέχνασμα με το
            // FytraMidnightSnapshotReceiver.kt): σύντομο WakeLock όσο περιμένουμε, ώστε μια στιγμιαία παύση
            // της εφαρμογής (π.χ. ένα permission dialog) να ΜΗΝ εμποδίσει την έγκαιρη απάντηση του αισθητήρα.
            // ΔΕΝ αγγίζει ΚΑΘΟΛΟΥ τη λογική υπολογισμού του delta από πάνω/παρακάτω, ΔΕΝ αγγίζει το God Mode.
            wakeLock = try {
                val pm = context.getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
                val wl = pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "FytraDebug:ClosedAppSteps")
                wl?.setReferenceCounted(false)
                wl?.acquire(16000L)
                wl
            } catch (e: Exception) { null }
            val retryRunnables = mutableListOf<Runnable>()
            lateinit var oneShotListener: SensorEventListener
            val timeoutRunnable = Runnable {
                if (resolved.compareAndSet(false, true)) {
                    try { sensorManager.unregisterListener(oneShotListener) } catch (e: Exception) {}
                    retryRunnables.forEach { timeoutHandler.removeCallbacks(it) }
                    try { if (wakeLock != null && wakeLock.isHeld) wakeLock.release() } catch (e: Exception) {}
                    Log.d(TAG, "checkClosedAppSteps: TIMEOUT (ο αισθητήρας δεν απάντησε εγκαίρως, μετά από επαναλαμβανόμενα flush) — resolve(available=false)")
                    val ret = JSObject(); ret.put("available", false); ret.put("delta", 0); ret.put("timedOut", true)
                    call.resolve(ret)
                }
            }
            oneShotListener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    if (!resolved.compareAndSet(false, true)) return
                    timeoutHandler.removeCallbacks(timeoutRunnable)
                    retryRunnables.forEach { timeoutHandler.removeCallbacks(it) }
                    try { if (wakeLock != null && wakeLock.isHeld) wakeLock.release() } catch (e: Exception) {}
                    try {
                        sensorManager.unregisterListener(this)
                        val rawValue = if (event.values.isNotEmpty()) event.values[0] else 0f
                        val prefs = context.getSharedPreferences(CLOSED_APP_PREFS_NAME, android.content.Context.MODE_PRIVATE)
                        var recoveredDelta = 0
                        var rebootDetected = false
                        var bootTsOut = 0L // ΝΕΟ: αν >0, η επανεκκίνηση έγινε σε αυτή τη "στιγμή" και τα βήματα-από-boot πιστώνονται στη ΣΩΣΤΗ μέρα (ό,τι μέρα είναι) μέσω lastKnownTs παρακάτω
                        if (hasStoredBefore) {
                            if (rawValue >= storedValueBefore) {
                                recoveredDelta = (rawValue - storedValueBefore).toInt()
                            } else {
                                rebootDetected = true
                                Log.d(TAG, "checkClosedAppSteps: εντοπίστηκε επανεκκίνηση συσκευής (νέα τιμή < αποθηκευμένη)")
                                // ΝΕΟ (ζητήθηκε ρητά): ο μετρητής μηδενίζει σε κάθε επανεκκίνηση, άρα η τωρινή τιμή = βήματα ΑΠΟ
                                // ΤΟ BOOT — αυτό το κομμάτι ΕΙΝΑΙ πάντα γνωστό με ασφάλεια, όποια μέρα κι αν έγινε το boot
                                // (ΔΙΟΡΘΩΘΗΚΕ: πριν περιοριζόταν μόνο σε boot "σήμερα" -> σε boot προηγούμενης μέρας
                                // επιστρεφόταν delta=0, χάνοντας άδικα ένα ανακτήσιμο κομμάτι). Το κομμάτι ΠΡΙΝ το boot
                                // (storedValueBefore -> στιγμή boot) παραμένει άγνωστο/χαμένο, όπως πάντα — ΔΕΝ το μαντεύουμε.
                                // Ασφάλεια: bootTs πρέπει να είναι ΜΕΤΑ την τελευταία γνωστή τιμή (storedTsBefore), αλλιώς
                                // κάτι δεν βγάζει νόημα και προτιμάμε delta=0. Όριο ασφαλείας 50.000 βήματα (ίδιο με πριν).
                                // Η ΣΩΣΤΗ ημερολογιακή μέρα του bootTsOut αποφασίζεται ήδη από το ΥΠΑΡΧΟΝ JS (lastKnownKey +
                                // fillGapDays στο index.html) — καμία αλλαγή χρειάζεται εκεί για αυτό το σημείο.
                                try {
                                    val bootTs = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()
                                    if (storedTsBefore > 0L && storedTsBefore <= bootTs + 60000L &&
                                        rawValue > 0f && rawValue <= 50000f) {
                                        recoveredDelta = rawValue.toInt()
                                        bootTsOut = bootTs
                                        Log.d(TAG, "checkClosedAppSteps: βήματα από boot = $recoveredDelta (bootTs=$bootTs)")
                                    }
                                } catch (e: Exception) { /* μη κρίσιμο: μένει delta=0 όπως πριν */ }
                            }
                        }
                        val nowMs = System.currentTimeMillis()
                        appendHourlySample(context, nowMs, rawValue)
                        prefs.edit()
                            .putFloat(KEY_LAST_RAW_STEP_COUNTER, rawValue)
                            .putLong(KEY_LAST_RAW_STEP_COUNTER_TS, nowMs)
                            .apply()
                        // ΔΙΟΡΘΩΣΗ ΠΡΑΓΜΑΤΙΚΟΥ BUG (ζητήθηκε ρητά, 6/11 — "ανοίγω την εφαρμογή, συγχρονίζεται
                        // κανονικά, ξανακλείνω, περπατάω άλλα 30, πατάω tap στο widget, μου δείχνει 90 αντί
                        // για 60 — διπλομέτρηση"): το widget έχει το ΔΙΚΟ ΤΟΥ, ξεχωριστό "σημάδι αναφοράς"
                        // (FytraStepsWidgetProvider.WIDGET_PREFS_NAME/KEY_WIDGET_LAST_RAW_STEP_COUNTER),
                        // ξεχωριστό ΕΠΙΤΗΔΕΣ από το παραπάνω KEY_LAST_RAW_STEP_COUNTER της εφαρμογής (βλ.
                        // σχόλιο στον ορισμό του στο FytraStepsWidgetProvider.kt — η διόρθωση ΤΟΥ "steal"
                        // bug). Το πρόβλημα: μέχρι τώρα, ΟΤΑΝ η εφαρμογή συγχρόνιζε κανονικά (ΕΔΩ, στο
                        // άνοιγμα), δεν προχωρούσε ΚΑΙ το σημάδι αναφοράς του widget — έτσι το widget, σε
                        // επόμενο tap, μετρούσε ΞΑΝΑ από το πολύ παλιό του σημάδι, "ξαναμετρώντας" βήματα
                        // που η εφαρμογή είχε ΗΔΗ πιστώσει, πάνω στο ήδη συγχρονισμένο σύνολο (διπλομέτρηση).
                        // ΛΥΣΗ: ΚΑΘΕ φορά που η εφαρμογή συγχρονίζεται εδώ (ό,τι κι αν βγήκε -- delta>0,
                        // delta=0, ή και reboot), προχωράμε ΚΑΙ το σημάδι αναφοράς του widget στο ΙΔΙΟ
                        // ακριβώς rawValue -- έτσι το widget ξέρει ότι "μέχρι εδώ έχει ήδη πιστωθεί" και το
                        // επόμενο tap θα μετρήσει ΜΟΝΟ τα πραγματικά καινούργια βήματα από εδώ και πέρα.
                        // ΚΑΜΙΑ επίδραση στο God Mode/v1/v2 -- απλή μεταφορά ΤΗΣ ΙΔΙΑΣ ήδη γνωστής τιμής
                        // raw σε ένα δεύτερο, καθαρά λογιστικό "σημάδι". ΚΑΜΙΑ παραβίαση του oneway (η
                        // εφαρμογή συνεχίζει να «οδηγεί» — απλά ενημερώνει το widget πού βρίσκεται, δεν
                        // αλλάζει καθόλου τον δικό της πραγματικό μετρητή βημάτων).
                        try {
                            context.getSharedPreferences(FytraStepsWidgetProvider.WIDGET_PREFS_NAME, android.content.Context.MODE_PRIVATE)
                                .edit()
                                .putFloat(FytraStepsWidgetProvider.KEY_WIDGET_LAST_RAW_STEP_COUNTER, rawValue)
                                .putLong(FytraStepsWidgetProvider.KEY_WIDGET_LAST_RAW_STEP_COUNTER_TS, nowMs)
                                .apply()
                        } catch (e: Exception) { /* μη κρίσιμο */ }
                        // ΝΕΟ (ΔΙΟΡΘΩΣΗ ΟΡΙΣΤΙΚΗ): ΜΟΝΟ εδώ, ΑΦΟΥ έχουμε ΗΔΗ γράψει εμείς οι ίδιοι τη νέα
                        // τιμή αναφοράς, ξεκλειδώνουμε τον διαγνωστικό listener -- από εδώ και πέρα, όποια
                        // ξανά-εγγραφή κάνει αυτός είναι πλέον αβλαβής (απλά θα ξαναγράψει περίπου την ίδια
                        // πρόσφατη τιμή, όχι θα σβήσει κάποιο ανεκτίμητο "κενό").
                        checkClosedAppStepsPending = false
                        Log.d(TAG, "checkClosedAppSteps: hasStoredBefore=$hasStoredBefore storedValueBefore=$storedValueBefore storedTsBefore=$storedTsBefore rawValue=$rawValue recoveredDelta=$recoveredDelta rebootDetected=$rebootDetected")
                        val ret = JSObject()
                        ret.put("available", true)
                        ret.put("delta", recoveredDelta)
                        ret.put("rebootDetected", rebootDetected)
                        // ΝΕΟ: πότε (σε ms, Unix epoch) καταγράφηκε για τελευταία φορά ΖΩΝΤΑΝΑ αυτός ο
                        // μετρητής, ΠΡΙΝ από το recoveredDelta -> επιτρέπει στο JS να αποφασίσει σε ΠΟΙΑ
                        // ημερολογιακή μέρα ανήκουν πραγματικά τα ανακτημένα βήματα, αντί να τα πιστώνει
                        // πάντα τυφλά στη "σημερινή". 0 αν δεν υπήρχε καμία προηγούμενη καταγραφή.
                        ret.put("lastKnownTs", if (bootTsOut > 0L) bootTsOut else storedTsBefore)
                        // ΝΕΟ (ζητήθηκε ρητά — "βήματα ΜΕΤΑ τα μεσάνυχτα να πιστώνονται στη ΣΗΜΕΡΙΝΗ μέρα,
                        // όχι στη χθεσινή, όταν η εφαρμογή έκλεισε ΠΡΙΝ τα μεσάνυχτα"): η τρέχουσα (ΤΩΡΑ)
                        // τιμή του μετρητή -> επιτρέπει στο JS να την αφαιρέσει από το μεσονύκτιο
                        // "στιγμιότυπο" της χθεσινής μέρας (βλ. FytraMidnightSnapshotReceiver.kt) και να
                        // υπολογίσει το ΑΚΡΙΒΕΣ "βήματα της σήμερας μέχρι τώρα", αντί να πιστώσει τυφλά ΟΛΟ
                        // το recoveredDelta σε ΜΙΑ μόνο μέρα (που θα ήταν λάθος αν μέρος του delta έγινε
                        // πριν ΚΑΙ μέρος μετά τα μεσάνυχτα).
                        ret.put("currentRaw", rawValue.toDouble())
                        call.resolve(ret)
                    } catch (e: Exception) {
                        // ΝΕΟ: αμυντικό ξεκλείδωμα -- αν έσκασε ΠΡΙΝ προλάβουμε να γράψουμε εμείς οι ίδιοι
                        // τη νέα τιμή (π.χ. σφάλμα στον υπολογισμό του delta), δεν πρέπει να μείνει το
                        // "κλείδωμα" μόνιμα ενεργό για την υπόλοιπη διάρκεια αυτής της συνεδρίας.
                        checkClosedAppStepsPending = false
                        call.reject("checkClosedAppSteps (listener) crashed: " + e.javaClass.simpleName + ": " + e.message)
                    }
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }
            // ΝΕΟ (ΔΙΟΡΘΩΣΗ ΟΡΙΣΤΙΚΗ bug απώλειας βημάτων — βλ. πλήρες σχόλιο στη δήλωση του
            // checkClosedAppStepsPending παραπάνω στην κλάση): "κλειδώνουμε" ΑΚΡΙΒΩΣ πριν εγγραφούμε στον
            // αισθητήρα, ώστε ο ξεχωριστός διαγνωστικός listener (onSensorChanged/TYPE_STEP_COUNTER
            // παρακάτω) να ΜΗΝ μπορεί να αντικαταστήσει την παλιά "πριν" τιμή μέχρι να την έχουμε
            // χρησιμοποιήσει/ενημερώσει εμείς οι ίδιοι.
            // ΔΙΟΡΘΩΘΗΚΕ (πραγματικό test, cold-start μετά από καθαρή επανεγκατάσταση): το κλείδωμα πρέπει
            // να ενεργοποιείται ΜΟΝΟ όταν υπάρχει ΗΔΗ μια έγκυρη παλιά τιμή να προστατέψουμε
            // (hasStoredBefore=true -- το σκηνικό των 24/10). Όταν ΔΕΝ υπάρχει καμία προηγούμενη τιμή
            // (hasStoredBefore=false, π.χ. πρώτη φορά μετά από εγκατάσταση), δεν υπάρχει τίποτα να
            // προστατευτεί -- το κλείδωμα τότε έκανε περισσότερο κακό παρά καλό, μπλοκάροντας άσκοπα τον
            // διαγνωστικό listener από το να φτιάξει έστω ΜΙΑ χρήσιμη πρώτη τιμή αναφοράς, αφήνοντας
            // ολόκληρο το επόμενο κλειστό διάστημα χωρίς ΚΑΝΕΝΑ σημείο αναφοράς για σύγκριση.
            checkClosedAppStepsPending = hasStoredBefore
            // ΝΕΟ: εγγραφή ΜΕ batching (maxReportLatencyUs=Int.MAX_VALUE) + άμεσο flush(), ΙΔΙΟ τέχνασμα με
            // το FytraMidnightSnapshotReceiver.kt — ζητάει να μας δοθεί η ΗΔΗ υπάρχουσα τιμή πιο άμεσα, δεν
            // δημιουργεί ψεύτικο βήμα. Αν δεν έχει τίποτα σε αναμονή, απλά δεν κάνει τίποτα.
            sensorManager.registerListener(oneShotListener, counterSensor, SensorManager.SENSOR_DELAY_FASTEST, Int.MAX_VALUE)
            try { sensorManager.flush(oneShotListener) } catch (e: Exception) {}
            // ΝΕΟ: επιπλέον επαναλαμβανόμενα flush() κάθε ~2s μέσα στο ίδιο παράθυρο αναμονής (15s) — περισσότερες
            // "ευκαιρίες" να απαντήσει ο αισθητήρας, αντί για μία μοναδική προσπάθεια.
            for (delayMs in longArrayOf(2000L, 4000L, 6000L, 9000L, 12000L)) {
                val retry = Runnable {
                    if (!resolved.get()) {
                        try { sensorManager.flush(oneShotListener) } catch (e: Exception) {}
                    }
                }
                retryRunnables.add(retry)
                timeoutHandler.postDelayed(retry, delayMs)
            }
            timeoutHandler.postDelayed(timeoutRunnable, 15000L)
        } catch (e: Exception) {
            try { if (wakeLock != null && wakeLock.isHeld) wakeLock.release() } catch (e2: Exception) {}
            // ΝΕΟ: αμυντικό ξεκλείδωμα — αν κάτι έσκασε ΠΡΙΝ προλάβει να στηθεί κανονικά ο μηχανισμός
            // αναμονής/retry (π.χ. ήδη μέσα στο try, πριν ή μετά το registerListener), δεν πρέπει να μείνει
            // το "κλείδωμα" μόνιμα ενεργό χωρίς κανέναν μηχανισμό να το ξεκλειδώσει ποτέ.
            checkClosedAppStepsPending = false
            call.reject("checkClosedAppSteps crashed: " + e.javaClass.simpleName + ": " + e.message)
        }
    }

    // ΝΕΟ: ο JS καλεί αυτό ΑΜΕΣΩΣ κάθε φορά που λαμβάνει ΚΑΝΟΝΙΚΑ (ζωντανά) ένα stepCounterUpdate event —
    // "επιβεβαιώνει" ότι το παρέλαβε, ώστε ο μετρητής KEY_PENDING_UNACKED_STEPS να ΜΗΝ συσσωρεύεται όσο η
    // εφαρμογή είναι κανονικά ανοιχτή. Fire-and-forget, καμία επίδραση στο God Mode/v1/v2.
    @PluginMethod
    fun acknowledgeNativeStep(call: PluginCall) {
        try {
            val prefs = context.getSharedPreferences(CLOSED_APP_PREFS_NAME, android.content.Context.MODE_PRIVATE)
            prefs.edit().putInt(KEY_PENDING_UNACKED_STEPS, 0).apply()
            call.resolve()
        } catch (e: Exception) {
            call.reject("acknowledgeNativeStep crashed: " + e.javaClass.simpleName + ": " + e.message)
        }
    }

    // ΝΕΟ: ο JS καλεί αυτό ΜΙΑ φορά, στην αρχή κάθε νέας session (μαζί με το checkClosedAppSteps) — δίνει
    // πίσω ΟΣΑ βήματα πιστώθηκαν από το God Mode ΧΩΡΙΣ να υπάρχει ζωντανός JS listener να τα παραλάβει
    // (π.χ. επειδή η εφαρμογή "έκλεισε" αλλά η διεργασία συνέχισε να τρέχει μέσω του Foreground Service),
    // και μηδενίζει τον μετρητή. Καμία επίδραση στο God Mode/v1/v2 — απλά ανακτά ό,τι χάθηκε λόγω απουσίας
    // JS. Βλ. πλήρες σχόλιο στο KEY_PENDING_UNACKED_STEPS στο companion object.
    @PluginMethod
    fun getAndClearPendingNativeSteps(call: PluginCall) {
        try {
            val prefs = context.getSharedPreferences(CLOSED_APP_PREFS_NAME, android.content.Context.MODE_PRIVATE)
            val pending = prefs.getInt(KEY_PENDING_UNACKED_STEPS, 0)
            prefs.edit().putInt(KEY_PENDING_UNACKED_STEPS, 0).apply()
            Log.d(TAG, "getAndClearPendingNativeSteps: pendingSteps=$pending")
            val ret = JSObject()
            ret.put("pendingSteps", pending)
            call.resolve(ret)
        } catch (e: Exception) {
            call.reject("getAndClearPendingNativeSteps crashed: " + e.javaClass.simpleName + ": " + e.message)
        }
    }

    // ============================================================================================
    // ΝΕΟ (ΔΙΟΡΘΩΣΗ ΠΡΑΓΜΑΤΙΚΟΥ BUG — "χάνονται τα βήματα μετά από κλείσιμο/restart"): εντοπίστηκε από
    // logs ότι το ήδη-υπολογισμένο σημερινό σύνολο βημάτων (dailyBaseline) αποθηκευόταν ΜΟΝΟ μέσω
    // localStorage του WebView (βλ. sset/sget στο index.html). Το localStorage ενός Android WebView
    // ΔΕΝ γράφεται συγχρονισμένα στον δίσκο — το Chromium προγραμματίζει το πραγματικό "commit" σε
    // ξεχωριστό νήμα, με μικρή καθυστέρηση. Αν η διεργασία σκοτωθεί απότομα (π.χ. swipe-away) πριν
    // προλάβει να ολοκληρωθεί αυτό το commit, η τιμή χάνεται σιωπηλά — επιβεβαιωμένο από logs όπου ένα
    // σωστά υπολογισμένο σύνολο (37) "εξαφανίστηκε" και στην επόμενη εκκίνηση το JS διάβασε 0.
    // ΛΥΣΗ: αποθηκεύουμε το ΙΔΙΟ σύνολο ΚΑΙ εδώ, σε Android SharedPreferences (ίδιο αρχείο με το ήδη
    // αποδεδειγμένα αξιόπιστο CLOSED_APP_PREFS_NAME — βλ. KEY_LAST_RAW_STEP_COUNTER παραπάνω, που ΔΕΝ
    // έχει χάσει ποτέ τιμή σε όλα τα logs), με commit() (ΣΥΓΧΡΟΝΙΣΜΕΝΗ εγγραφή — μπλοκάρει μέχρι να
    // γραφτεί πραγματικά στον δίσκο, σε αντίθεση με το apply()/localStorage). Το JS στο index.html
    // χρησιμοποιεί αυτό ΜΟΝΟ ως "δίχτυ ασφαλείας": αν η τιμή εδώ είναι ΜΕΓΑΛΥΤΕΡΗ από αυτή που διάβασε
    // από το localStorage ΓΙΑ ΤΗΝ ΙΔΙΑ ακριβώς ημέρα, χρησιμοποιεί αυτή — ΔΕΝ αντικαθιστά ποτέ το
    // localStorage ως κύρια αποθήκη (ιστορικό πολλών ημερών, εβδομαδιαία/μηνιαία στατιστικά κ.λπ.
    // παραμένουν ΑΝΕΠΗΡΕΑΣΤΑ). ΚΑΜΙΑ επίδραση στο God Mode/v1/v2 — αποθηκεύει ένα ΗΔΗ υπολογισμένο
    // νούμερο, δεν αλλάζει πώς υπολογίζεται.
    // ============================================================================================
    // ΝΕΟ: αποθηκεύει (ΣΥΓΧΡΟΝΙΣΜΕΝΑ, commit()) το ήδη υπολογισμένο σύνολο βημάτων "dayKey"/"steps" που
    // στέλνει το JS. Καλείται ΚΑΘΕ φορά που το JS αποθηκεύει το σημερινό σύνολο (βλ. saveTodayStepsLocalOnly
    // στο index.html) — fire-and-forget, καμία επίδραση σε τίποτα άλλο.
    @PluginMethod
    fun saveDailyBaselineNative(call: PluginCall) {
        try {
            val dayKey = call.getString("dayKey") ?: ""
            val steps = call.getInt("steps") ?: 0
            var committed = false
            synchronized(DAILY_BASELINE_LOCK) {
                val prefs = context.getSharedPreferences(CLOSED_APP_PREFS_NAME, android.content.Context.MODE_PRIVATE)
                committed = prefs.edit()
                    .putString(KEY_DAILY_BASELINE_DAYKEY, dayKey)
                    .putInt(KEY_DAILY_BASELINE_STEPS, steps)
                    .commit() // ΣΚΟΠΙΜΑ commit() (συγχρονισμένο), όχι apply() — βλ. πλήρες σχόλιο παραπάνω
                // ΔΙΟΡΘΩΣΗ ΔΙΠΛΗΣ ΜΕΤΡΗΣΗΣ WIDGET (βλ. πλήρες σχόλιο στη δήλωση baselineSnapshotStepCount):
                // το "steps" εδώ ΗΔΗ περιλαμβάνει όλα τα βήματα του τρέχοντος session (dailyBaseline+steps
                // από το JS) — κρατάμε στιγμιότυπο του internalStepCount ΑΥΤΗ τη στιγμή, ώστε το
                // pushWidgetUpdateFromNativeCredit() να προσθέτει ΜΟΝΟ τα ΝΕΑ βήματα από εδώ και πέρα,
                // ποτέ ξανά ολόκληρο το session.
                baselineSnapshotStepCount = internalStepCount
            }
            // ΝΕΟ (ΔΙΑΓΝΩΣΤΙΚΟ — το self-heal στο JS ΔΕΝ ενεργοποιήθηκε ποτέ στο προηγούμενο τεστ, άρα
            // πρέπει να δούμε ρητά αν αυτό το commit() όντως πετυχαίνει): commit() επιστρέφει false αν
            // αποτύχει να γράψει στον δίσκο (π.χ. χώρος δίσκου). ΚΑΜΙΑ επίδραση στη λογική.
            Log.d(TAG, "saveDailyBaselineNative: dayKey=$dayKey steps=$steps commit()=$committed")
            call.resolve()
        } catch (e: Exception) {
            Log.d(TAG, "saveDailyBaselineNative ΕΣΚΑΣΕ: " + e.javaClass.simpleName + ": " + e.message)
            try { call.resolve() } catch (e2: Exception) {}
        }
    }

    // ΝΕΟ: διαβάζει πίσω ό,τι αποθηκεύτηκε παραπάνω -> {dayKey, steps}. Το JS το χρησιμοποιεί ΜΟΝΟ ως
    // δίχτυ ασφαλείας κατά το restore (βλ. πλήρες σχόλιο παραπάνω).
    @PluginMethod
    fun loadDailyBaselineNative(call: PluginCall) {
        try {
            val prefs = context.getSharedPreferences(CLOSED_APP_PREFS_NAME, android.content.Context.MODE_PRIVATE)
            val ret = JSObject()
            val dk = prefs.getString(KEY_DAILY_BASELINE_DAYKEY, "") ?: ""
            val st = prefs.getInt(KEY_DAILY_BASELINE_STEPS, 0)
            ret.put("dayKey", dk)
            ret.put("steps", st)
            // ΝΕΟ (ΔΙΑΓΝΩΣΤΙΚΟ — ίδιος λόγος με το saveDailyBaselineNative παραπάνω).
            Log.d(TAG, "loadDailyBaselineNative: διάβασε dayKey=$dk steps=$st")
            call.resolve(ret)
        } catch (e: Exception) {
            call.reject("loadDailyBaselineNative crashed: " + e.javaClass.simpleName + ": " + e.message)
        }
    }

    // ============================================================================================
    // ΝΕΟ (5/11, ζητήθηκε ρητά): home-screen WIDGET που δείχνει τα σημερινά βήματα/kcal/km ΧΩΡΙΣ να
    // ανοίγει η εφαρμογή. Αυτή η μέθοδος ΔΕΝ υπολογίζει ΤΙΠΟΤΑ η ίδια — απλά αποθηκεύει τα ΗΔΗ
    // υπολογισμένα, τελικά νούμερα που της στέλνει το JS (βλ. FytraStepEngine.updateWidgetNative στο
    // index.html, καλείται από renderSteps() — ΑΚΡΙΒΩΣ τα ίδια νούμερα που βλέπει ο χρήστης στην οθόνη
    // του), σε ΔΙΚΟ ΤΗΣ, ξεχωριστό SharedPreferences αρχείο, και μετά ζητάει από το Android να
    // ξαναζωγραφίσει όλα τα ενεργά widgets. ΚΑΜΙΑ απολύτως επίδραση στο God Mode/v1/v2 filter ή σε
    // οποιοδήποτε άλλο κλειδί/μηχανισμό μέτρησης — καθαρά ένα "display cache" για το widget.
    // ============================================================================================
    @PluginMethod
    fun updateWidgetData(call: PluginCall) {
        try {
            val stepsVal = call.getInt("steps") ?: 0
            val kcalVal = call.getInt("kcal") ?: 0
            val kmVal = call.getDouble("km") ?: 0.0
            // ΝΕΟ: ο εξατομικευμένος διασκελισμός (βλ. KEY_WIDGET_STRIDE_M στο FytraStepsWidgetProvider.kt) —
            // αποθηκεύεται ΜΟΝΟ ως cache για να τον χρησιμοποιεί η creditOneStep() παρακάτω όταν δεν υπάρχει
            // καθόλου ζωντανό JS. Αν δεν σταλεί (παλιότερο JS), κρατάμε ό,τι ήδη είχε αποθηκευτεί.
            val strideVal = call.getDouble("strideM")
            val goalVal = call.getInt("goal")
            // ΔΙΟΡΘΩΣΗ (applicationContext, ίδιος λόγος με pushWidgetUpdateFromNativeCredit): χρησιμοποιούμε
            // ΠΑΝΤΟΤΕ το process-level context εδώ, όχι το (πιθανόν ήδη δεμένο με καταστραμμένο Activity) context.
            val appCtx = context.applicationContext ?: context
            val prefs = appCtx.getSharedPreferences(FytraStepsWidgetProvider.WIDGET_PREFS_NAME, android.content.Context.MODE_PRIVATE)
            val miscEditor = prefs.edit()
            var hasMiscChange = false
            if (strideVal != null && strideVal > 0.0) {
                miscEditor.putFloat(FytraStepsWidgetProvider.KEY_WIDGET_STRIDE_M, strideVal.toFloat())
                hasMiscChange = true
            }
            if (goalVal != null && goalVal > 0) {
                miscEditor.putInt(FytraStepsWidgetProvider.KEY_WIDGET_GOAL, goalVal)
                hasMiscChange = true
            }
            if (hasMiscChange) miscEditor.apply()
            // ΝΕΟ: τα βήματα/kcal/km περνάνε πλέον από τον ΚΟΙΝΟ φρουρό (writeWidgetDisplayCacheGuarded) —
            // βλ. πλήρες σχόλιο εκεί. Διορθώνει το "μηδενίζει μόλις ανοίξω την εφαρμογή" bug.
            writeWidgetDisplayCacheGuarded(appCtx, stepsVal, kcalVal, kmVal.toFloat())
            call.resolve()
        } catch (e: Exception) {
            Log.d(TAG, "updateWidgetData ΕΣΚΑΣΕ: " + e.javaClass.simpleName + ": " + e.message)
            try { call.resolve() } catch (e2: Exception) {}
        }
    }

    // ============================================================================================
    // ΝΕΟ (5/11, θέματα widget — ζητήθηκε ρητά): επιλογή θέματος χρώματος για το widget ΜΕΣΑ από την
    // εφαρμογή (εναλλακτικά στο κύκλωμα θεμάτων πατώντας το κουμπί παλέτας πάνω στο ίδιο το widget, βλ.
    // FytraStepsWidgetProvider.onReceive/ACTION_CYCLE_THEME). Αποθηκεύει ΜΟΝΟ έναν δείκτη (0-5) στο ίδιο
    // "display cache" SharedPreferences αρχείο — καμία επίδραση σε τίποτα άλλο.
    // ============================================================================================
    @PluginMethod
    fun setWidgetTheme(call: PluginCall) {
        try {
            val raw = call.getInt("themeIndex") ?: 0
            val clamped = if (raw in 0 until FytraStepsWidgetProvider.THEME_COUNT) raw else 0
            val prefs = context.getSharedPreferences(FytraStepsWidgetProvider.WIDGET_PREFS_NAME, android.content.Context.MODE_PRIVATE)
            prefs.edit().putInt(FytraStepsWidgetProvider.KEY_WIDGET_THEME_INDEX, clamped).apply()
            FytraStepsWidgetProvider.requestWidgetUpdate(context)
            call.resolve()
        } catch (e: Exception) {
            Log.d(TAG, "setWidgetTheme ΕΣΚΑΣΕ: " + e.javaClass.simpleName + ": " + e.message)
            try { call.resolve() } catch (e2: Exception) {}
        }
    }

    // Διαβάζει πίσω τον τρέχοντα δείκτη θέματος (χρησιμοποιείται από το JS για να δείξει ποιο θέμα είναι
    // ήδη επιλεγμένο όταν ανοίγει ο selector μέσα στην εφαρμογή).
    @PluginMethod
    fun getWidgetTheme(call: PluginCall) {
        try {
            val prefs = context.getSharedPreferences(FytraStepsWidgetProvider.WIDGET_PREFS_NAME, android.content.Context.MODE_PRIVATE)
            val ret = JSObject()
            ret.put("themeIndex", prefs.getInt(FytraStepsWidgetProvider.KEY_WIDGET_THEME_INDEX, 0))
            call.resolve(ret)
        } catch (e: Exception) {
            call.reject("getWidgetTheme crashed: " + e.javaClass.simpleName + ": " + e.message)
        }
    }

    // ============================================================================================
    // ΝΕΟ (5/11, ζητήθηκε ρητά — "πώς θα ξέρει ο χρήστης ότι υπάρχει widget;"): ζητάει από το ίδιο το
    // Android να εμφανίσει το επίσημο, μονό-κλικ system dialog "Προσθήκη widget στην αρχική οθόνη;"
    // (AppWidgetManager.requestPinAppWidget, διαθέσιμο ΜΟΝΟ από Android 8.0/API 26 και πάνω, ΚΑΙ μόνο
    // αν το launcher της συσκευής το υποστηρίζει -> γι' αυτό ελέγχουμε isRequestPinAppWidgetSupported
    // πρώτα). Επιστρέφει { supported, requested } ώστε το JS να δείξει το κατάλληλο μήνυμα -> σε
    // supported=false, το UI δείχνει απλές χειροκίνητες οδηγίες αντί να αποτύχει σιωπηλά. ΚΑΜΙΑ
    // επίδραση στο God Mode/v1/v2 filter -- καθαρά ένα system-level UI dialog.
    // ============================================================================================
    @PluginMethod
    fun requestPinWidget(call: PluginCall) {
        val ret = JSObject()
        try {
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) {
                ret.put("supported", false)
                ret.put("requested", false)
                call.resolve(ret)
                return
            }
            val appWidgetManager = context.getSystemService(android.appwidget.AppWidgetManager::class.java)
            if (appWidgetManager == null || !appWidgetManager.isRequestPinAppWidgetSupported) {
                ret.put("supported", false)
                ret.put("requested", false)
                call.resolve(ret)
                return
            }
            val provider = android.content.ComponentName(context, FytraStepsWidgetProvider::class.java)
            val requested = appWidgetManager.requestPinAppWidget(provider, null, null)
            Log.d(TAG, "requestPinWidget: requested=$requested")
            ret.put("supported", true)
            ret.put("requested", requested)
            call.resolve(ret)
        } catch (e: Exception) {
            Log.d(TAG, "requestPinWidget ΕΣΚΑΣΕ: " + e.javaClass.simpleName + ": " + e.message)
            ret.put("supported", false)
            ret.put("requested", false)
            try { call.resolve(ret) } catch (e2: Exception) {}
        }
    }

    // ΝΕΟ (ΦΑΣΗ 1 — ΜΟΝΟ ΔΙΑΓΝΩΣΤΙΚΟ, ΚΑΜΙΑ ΕΠΙΔΡΑΣΗ ΣΤΗ ΜΕΤΡΗΣΗ): απλά τυπώνει στα logs (ίδιο tag
    // FytraDebug, ώστε να φαίνεται στο "Δες logs (debug)") τα δύο νούμερα hardwareDelta/godModePending
    // που ΗΔΗ υπολογίζονται στο JS (enterApp() στο index.html) μετά από checkClosedAppSteps() και
    // getAndClearPendingNativeSteps() αντίστοιχα. ΔΕΝ διαβάζει, ΔΕΝ γράφει και ΔΕΝ καθαρίζει ΚΑΝΕΝΑ
    // SharedPreferences κλειδί, ΔΕΝ αγγίζει internalStepCount/dailyBaseline/God Mode/v1/v2 — αμιγώς
    // Log.d() πάνω σε ό,τι ήδη του δόθηκε ως παράμετρος. Σκοπός: να φανεί στα logs πόσο κοντά/μακριά
    // είναι τα δύο νούμερα σε πραγματικές δοκιμές "τελείως κλειστή εφαρμογή", πριν αποφασιστεί αν θα
    // χρησιμοποιηθεί το hardwareDelta ως κύρια πηγή για αυτό το σενάριο (ΦΑΣΗ 2 — ξεχωριστή αλλαγή).
    @PluginMethod
    fun logReconcileShadow(call: PluginCall) {
        try {
            val hardwareDelta = call.getInt("hardwareDelta") ?: 0
            val godModePending = call.getInt("godModePending") ?: 0
            val diff = hardwareDelta - godModePending
            Log.d(TAG, "RECONCILE_SHADOW: hardwareDelta=$hardwareDelta godModePending=$godModePending diff=$diff (μόνο διαγνωστικό — καμία επίδραση στη μέτρηση)")
            call.resolve()
        } catch (e: Exception) {
            // Καθαρά διαγνωστικό — ποτέ δεν πρέπει να σπάσει τίποτα αν αποτύχει.
            try { call.resolve() } catch (e2: Exception) {}
        }
    }

    // ΝΕΟ (ΔΙΑΓΝΩΣΤΙΚΟ ΜΟΝΟ — ζητήθηκε ρητά για να εντοπιστεί γιατί ένα σωστά υπολογισμένο hardware
    // delta (π.χ. 47 βήματα) φαινόταν να "εξαφανίζεται" από την εμφανιζόμενη οθόνη): καταγράφει στα ίδια
    // logs (FytraDebug) ΕΝΑ ελεύθερο μήνυμα που φτιάχνει το JS ακριβώς στο σημείο όπου γίνεται (ή όχι) η
    // πίστωση hardware βημάτων στο dailyBaseline. ΔΕΝ διαβάζει, ΔΕΝ υπολογίζει, ΔΕΝ αλλάζει ΤΙΠΟΤΑ — απλά
    // τυπώνει το string που του δίνεται. Καμία επίδραση σε God Mode/v1/v2 ή σε οποιονδήποτε υπολογισμό.
    @PluginMethod
    fun logHwCredit(call: PluginCall) {
        try {
            val msg = call.getString("msg") ?: ""
            Log.d(TAG, "HW_CREDIT: $msg (μόνο διαγνωστικό — καμία επίδραση στη μέτρηση)")
            call.resolve()
        } catch (e: Exception) {
            try { call.resolve() } catch (e2: Exception) {}
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_STEP_COUNTER -> {
                Log.d(TAG, "onSensorChanged (Samsung step counter, ΜΟΝΟ diag) value=" + (if (event.values.isNotEmpty()) event.values[0] else "?"))
                // ΝΕΟ (Σενάριο Β): αποθηκεύουμε συνεχώς την τελευταία γνωστή τιμή σε SharedPreferences
                // (persistent — επιβιώνει ακόμα κι αν σκοτωθεί η διεργασία) ΜΟΝΟ ώστε το ξεχωριστό
                // checkClosedAppSteps() να μπορεί αργότερα να υπολογίσει πόσα βήματα έγιναν όσο η
                // εφαρμογή ήταν ΕΝΤΕΛΩΣ κλειστή. Αυτός ο κλάδος (TYPE_STEP_COUNTER) ήταν ΗΔΗ "μόνο
                // διαγνωστικός" — άσχετος με το πραγματικό μέτρημα του God Mode/v1/v2 filter, που γίνεται
                // αποκλειστικά στους κλάδους TYPE_LINEAR_ACCELERATION/TYPE_ACCELEROMETER παρακάτω. Καμία
                // επίδραση σε αυτούς.
                // ΝΕΟ (ΔΙΟΡΘΩΣΗ ΟΡΙΣΤΙΚΗ bug απώλειας βημάτων — βλ. πλήρες σχόλιο στη δήλωση του
                // checkClosedAppStepsPending πιο πάνω στην κλάση): όσο το checkClosedAppSteps() περιμένει
                // ακόμα απάντηση (ή έχει κάνει ήδη timeout χωρίς να πετύχει) ΣΕ ΑΥΤΗ τη συνεδρία, ΔΕΝ
                // επιτρέπουμε σε αυτόν τον listener να αντικαταστήσει την παλιά "πριν" τιμή -- αλλιώς το
                // checkClosedAppSteps() θα χάσει ΟΡΙΣΤΙΚΑ την ευκαιρία να την χρησιμοποιήσει/ξαναδοκιμάσει.
                if (event.values.isNotEmpty()) {
                    if (checkClosedAppStepsPending) {
                        Log.d(TAG, "onSensorChanged (Samsung step counter, ΜΟΝΟ diag): παράλειψη εγγραφής -- εκκρεμεί ακόμα checkClosedAppSteps()")
                    } else {
                        try {
                            context.getSharedPreferences(CLOSED_APP_PREFS_NAME, android.content.Context.MODE_PRIVATE)
                                .edit()
                                .putFloat(KEY_LAST_RAW_STEP_COUNTER, event.values[0])
                                .putLong(KEY_LAST_RAW_STEP_COUNTER_TS, System.currentTimeMillis())
                                .apply()
                        } catch (e: Exception) { /* μη κρίσιμο — δεν επηρεάζει τη μέτρηση */ }
                    }
                }
            }
            Sensor.TYPE_STEP_DETECTOR -> {
                Log.d(TAG, "onSensorChanged (Samsung step detector, ΜΟΝΟ diag) ΚΛΗΘΗΚΕ")
            }
            Sensor.TYPE_LINEAR_ACCELERATION, Sensor.TYPE_ACCELEROMETER -> {
                updateEstimatedSampleRate(event.timestamp)
                processAccelSample(event)
            }
            Sensor.TYPE_GRAVITY -> {
                osGravity[0] = event.values[0]; osGravity[1] = event.values[1]; osGravity[2] = event.values[2]
                osGravityAvailable = true
            }
            Sensor.TYPE_GYROSCOPE -> {
                processGyroSample(event)
            }
            Sensor.TYPE_PRESSURE -> {
                // ΝΕΟ: απλή προσθήκη στο ιστορικό — η ίδια η ανάλυση τάσης γίνεται μόνο όποτε χρειαστεί
                // (κατά την επιβεβαίωση ομάδας βημάτων), όχι σε κάθε δείγμα, για ελάχιστη επιβάρυνση.
                val nowMs = System.currentTimeMillis()
                barometerHistory.addLast(nowMs to event.values[0])
                while (barometerHistory.size > V2_BAROMETER_BUFFER_MAX) barometerHistory.removeFirst()
            }
        }
    }

    // ΝΕΟ (v2): εκτιμά τον πραγματικό ρυθμό δειγματοληψίας από τα ίδια τα timestamps του αισθητήρα.
    private fun updateEstimatedSampleRate(timestampNs: Long) {
        if (lastEventTimestampNs != 0L) {
            val dtMs = (timestampNs - lastEventTimestampNs) / 1_000_000.0
            if (dtMs in 1.0..200.0) {
                estimatedSampleIntervalMs = estimatedSampleIntervalMs * 0.9 + dtMs * 0.1
                val desired = (1000.0 / estimatedSampleIntervalMs * V2_TARGET_WINDOW_SEC).toInt()
                v2RingBufferSize = desired.coerceIn(V2_MIN_BUFFER_SAMPLES, V2_MAX_BUFFER_SAMPLES)
            }
        }
        lastEventTimestampNs = timestampNs
    }

    private fun processGyroSample(event: SensorEvent) {
        val wx = event.values[0]; val wy = event.values[1]; val wz = event.values[2]
        val omega = sqrt((wx * wx + wy * wy + wz * wz).toDouble())
        latestGyroRms = latestGyroRms * 0.8 + omega * 0.2
        if (latestGyroRms < gyroBaselineRms) {
            gyroBaselineRms = gyroBaselineRms * 0.95 + latestGyroRms * 0.05
        } else {
            gyroBaselineRms = gyroBaselineRms * V2_GYRO_BASELINE_ALPHA + latestGyroRms * (1 - V2_GYRO_BASELINE_ALPHA)
        }
        // ΝΕΟ: ΑΠΟΛΥΤΟ καπάκι — χωρίς αυτό, ένα αρκετά μακρύ, σταθερό κούνημα (ακόμα κι αν ξεκινήσει
        // αμέσως, χωρίς καμία στιγμή ηρεμίας πριν) θα μπορούσε τελικά να "πείσει" τη βάση ότι το ίδιο το
        // κούνημα είναι φυσιολογικό, μηδενίζοντας ουσιαστικά την άμυνα του γυροσκοπίου.
        gyroBaselineRms = gyroBaselineRms.coerceAtMost(V2_GYRO_BASELINE_MAX_CAP)
        // ΝΕΟ (phase-correlation, μόνο διαγνωστικό): εντοπίζουμε πότε η περιστροφή ξεπερνάει αισθητά την
        // "ήσυχη" βάση της — αυτό θεωρείται μια "κορυφή" περιστροφής, παρόμοια λογική με το πώς εντοπίζουμε
        // κορυφές επιτάχυνσης στο processAccelSample. Χρησιμοποιείται ΜΟΝΟ για να μετρήσουμε αν συμβαίνει
        // κοντά χρονικά σε κάθε πιστωμένο βήμα — καμία επίδραση στο πραγματικό μέτρημα προς το παρόν.
        val nowMs = System.currentTimeMillis()
        val peakThreshold = gyroBaselineRms * 1.8 + 0.05
        if (latestGyroRms > peakThreshold && !gyroRisingForPeak && (nowMs - lastGyroPeakTimeMs) > PHASE_GYRO_PEAK_MIN_INTERVAL_MS) {
            gyroRisingForPeak = true
            lastGyroPeakTimeMs = nowMs
        } else if (latestGyroRms < peakThreshold * 0.6) {
            gyroRisingForPeak = false
        }
    }

    // ΝΕΟ (phase-correlation, ΜΟΝΟ διαγνωστικό): καλείται στη στιγμή που πιστώνεται ένα βήμα, ελέγχει αν
    // υπήρξε "κορυφή" γυροσκοπίου κοντά χρονικά (μέσα σε PHASE_MATCH_WINDOW_MS), και καταγράφει το ποσοστό
    // ταιριάσματος στα τελευταία PHASE_HISTORY_SIZE βήματα — ΔΕΝ επηρεάζει την απόφαση καταμέτρησης ακόμα.
    private fun recordPhaseCorrelation(stepTimeMs: Long) {
        val matched = abs(stepTimeMs - lastGyroPeakTimeMs) <= PHASE_MATCH_WINDOW_MS
        recentPhaseMatches.addLast(matched)
        while (recentPhaseMatches.size > PHASE_HISTORY_SIZE) recentPhaseMatches.removeFirst()
        if (recentPhaseMatches.size >= PHASE_HISTORY_SIZE) {
            val matchRate = recentPhaseMatches.count { it } / PHASE_HISTORY_SIZE.toDouble()
            Log.d(TAG, "PHASE_CORRELATION matchRate=" + String.format("%.2f", matchRate) + " (τελευταία " + PHASE_HISTORY_SIZE + " βήματα, μόνο διαγνωστικό)")
        }
    }

    // ΝΕΟ (συνέπεια κατεύθυνσης ανά άξονα, ΜΟΝΟ ΔΙΑΓΝΩΣΤΙΚΟ — βλ. πλήρη εξήγηση στις σταθερές
    // AXIS_DIRECTION_* παραπάνω). Καλείται σε κάθε υποψήφιο χτύπημα, ΠΡΙΝ την τελική απόφαση —
    // υπολογίζει πόσο "όμοια" είναι η κατεύθυνση (x,y,z) με το προηγούμενο χτύπημα.
    private fun recordAxisDirection(x: Float, y: Float, z: Float) {
        val mag = sqrt((x * x + y * y + z * z).toDouble())
        if (mag < 0.01) return // πολύ αδύναμο σήμα για αξιόπιστη κατεύθυνση, αγνοείται
        val dir = doubleArrayOf(x / mag, y / mag, z / mag)

        val prev = lastPeakDirection
        if (prev != null) {
            // Συνημιτονική ομοιότητα: 1.0 = πανομοιότυπη κατεύθυνση, 0.0 = κάθετες, -1.0 = αντίθετη.
            val similarity = prev[0] * dir[0] + prev[1] * dir[1] + prev[2] * dir[2]
            recentDirectionSimilarities.addLast(similarity)
            while (recentDirectionSimilarities.size > AXIS_DIRECTION_HISTORY_SIZE) recentDirectionSimilarities.removeFirst()
            if (recentDirectionSimilarities.size >= AXIS_DIRECTION_HISTORY_SIZE) {
                val avgSimilarity = recentDirectionSimilarities.average()
                Log.d(TAG, "AXIS_DIRECTION avgSimilarity=" + String.format("%.2f", avgSimilarity) + " (τελευταία " + AXIS_DIRECTION_HISTORY_SIZE + " βήματα, μόνο διαγνωστικό — 1.00=ίδια κατεύθυνση κάθε φορά)")
            }
        }
        lastPeakDirection = dir
    }

    // ΝΕΟ (καθετότητα, ΜΟΝΟ ΔΙΑΓΝΩΣΤΙΚΟ): καταγράφει το μέσο ποσοστό καθετότητας των τελευταίων υποψήφιων
    // χτυπημάτων. Χαμηλή μέση τιμή = η δύναμη έρχεται κυρίως πλάγια, όχι κάθετα -- ασυνήθιστο για
    // πραγματικό βήμα, πιθανό σημάδι χτυπήματος από «λάθος» κατεύθυνση.
    private fun recordVerticality() {
        recentVerticalityRatios.addLast(lastVerticalityRatio)
        while (recentVerticalityRatios.size > AXIS_DIRECTION_HISTORY_SIZE) recentVerticalityRatios.removeFirst()
        if (recentVerticalityRatios.size >= AXIS_DIRECTION_HISTORY_SIZE) {
            val avgVerticality = recentVerticalityRatios.average()
            Log.d(TAG, "VERTICALITY avgRatio=" + String.format("%.2f", avgVerticality) + " (τελευταία " + AXIS_DIRECTION_HISTORY_SIZE + " βήματα, μόνο διαγνωστικό — 1.00=όλη η δύναμη κάθετη)")
        }
    }

    // ΝΕΟ (οριζόντια κλίση, ΜΟΝΟ ΔΙΑΓΝΩΣΤΙΚΟ): χρησιμοποιεί το ΗΔΗ υπάρχον, γρήγορο gravity[] (το ίδιο
    // που χρησιμοποιεί το v1) -- εδώ ΔΕΝ χρειαζόμαστε αργό φίλτρο, θέλουμε την τωρινή θέση, όχι αλλαγή με
    // τον χρόνο. Υπολογίζει τι ποσοστό της βαρύτητας πέφτει στον άξονα Z (μέσα-έξω από την οθόνη) σε
    // σχέση με το σύνολο -- 1.0 = κινητό εντελώς επίπεδο/οριζόντιο σαν να είναι πάνω σε τραπέζι.
    private fun recordHorizontalOrientation() {
        val gMag = sqrt((gravity[0] * gravity[0] + gravity[1] * gravity[1] + gravity[2] * gravity[2]).toDouble())
        if (gMag < 0.1) return
        val horizontalRatio = (abs(gravity[2]) / gMag).coerceIn(0.0, 1.0)
        lastHorizontalRatio = horizontalRatio // ΝΕΟ: εκτίθεται στο God Mode, βλ. godModeShouldSuppressCredit()
        recentHorizontalRatios.addLast(horizontalRatio)
        while (recentHorizontalRatios.size > HORIZONTAL_ORIENTATION_HISTORY_SIZE) recentHorizontalRatios.removeFirst()
        if (recentHorizontalRatios.size >= HORIZONTAL_ORIENTATION_HISTORY_SIZE) {
            val avgHorizontal = recentHorizontalRatios.average()
            Log.d(TAG, "HORIZONTAL_ORIENTATION avgRatio=" + String.format("%.2f", avgHorizontal) + " (τελευταία " + HORIZONTAL_ORIENTATION_HISTORY_SIZE + " βήματα, μόνο διαγνωστικό — 1.00=κινητό εντελώς οριζόντιο)")
        }
    }

    // ΝΕΟ (συνέπεια έντασης, ΜΟΝΟ ΔΙΑΓΝΩΣΤΙΚΟ): συντελεστής διακύμανσης (τυπική απόκλιση / μέσος όρος)
    // των τελευταίων εντάσεων -- πολύ χαμηλή τιμή = τα χτυπήματα είναι ύποπτα «πανομοιότυπα».
    private fun recordAmplitudeConsistency(amplitude: Double) {
        recentAmplitudesForConsistency.addLast(amplitude)
        while (recentAmplitudesForConsistency.size > AMPLITUDE_CONSISTENCY_HISTORY_SIZE) recentAmplitudesForConsistency.removeFirst()
        if (recentAmplitudesForConsistency.size >= AMPLITUDE_CONSISTENCY_HISTORY_SIZE) {
            val mean = recentAmplitudesForConsistency.average()
            if (mean > 0.001) {
                val variance = recentAmplitudesForConsistency.map { (it - mean) * (it - mean) }.average()
                val stdDev = sqrt(variance)
                val coeffOfVariation = stdDev / mean
                Log.d(TAG, "AMPLITUDE_CONSISTENCY coeffOfVariation=" + String.format("%.3f", coeffOfVariation) + " (τελευταία " + AMPLITUDE_CONSISTENCY_HISTORY_SIZE + " βήματα, μόνο διαγνωστικό — 0.0=πανομοιότυπη ένταση κάθε φορά)")
            }
        }
    }

    // ΝΕΟ (ησυχία ανάμεσα σε βήματα, ΜΟΝΟ ΔΙΑΓΝΩΣΤΙΚΟ): καταγράφει τον μέσο όρο κίνησης από το προηγούμενο
    // χτύπημα μέχρι τώρα, μετά μηδενίζει τον μετρητή για να ξεκινήσει η μέτρηση του επόμενου διαστήματος.
    private fun recordInterStepStillness() {
        if (interStepSampleCount > 0) {
            val avgEnergy = interStepEnergySum / interStepSampleCount
            Log.d(TAG, "INTER_STEP_STILLNESS avgEnergy=" + String.format("%.4f", avgEnergy) + " samples=" + interStepSampleCount + " (μόνο διαγνωστικό — χαμηλό=απόλυτη ησυχία ανάμεσα σε χτυπήματα)")
        }
        interStepEnergySum = 0.0
        interStepSampleCount = 0
    }

    // ΝΕΟ (ακινησία στάσης, ΜΟΝΟ ΔΙΑΓΝΩΣΤΙΚΟ): συγκρίνει την τωρινή κατεύθυνση βαρύτητας με αυτή από πριν
    // GRAVITY_DRIFT_WINDOW_MS χιλιοστά του δευτερολέπτου — μεγάλη γωνιακή διαφορά = το σώμα/κινητό άλλαξε
    // αισθητά κλίση/στάση (σύμφωνο με πραγματικό περπάτημα), μηδενική διαφορά = απόλυτη ακινησία στάσης.
    // ΔΙΑΒΑΖΕΙ μόνο την ήδη υπάρχουσα μεταβλητή gravity[] — δεν την τροποποιεί, δεν επηρεάζει το v1.
    private fun recordGravityDrift(x: Float, y: Float, z: Float) {
        // ΝΕΟ: ενημερώνει ΜΟΝΟ το δικό του, ξεχωριστό, αργό φίλτρο (slowGravity) — ΔΕΝ αγγίζει το gravity[]
        // που χρησιμοποιεί το πραγματικό μέτρημα βημάτων.
        if (!slowGravityInit) { slowGravity[0] = x; slowGravity[1] = y; slowGravity[2] = z; slowGravityInit = true }
        val slowAlpha = 0.995f // ~2 δευτ. σταθερά προσαρμογής -- πολύ πιο αργό από το γρήγορο gravity[] (alpha=0.8)
        slowGravity[0] = slowAlpha * slowGravity[0] + (1 - slowAlpha) * x
        slowGravity[1] = slowAlpha * slowGravity[1] + (1 - slowAlpha) * y
        slowGravity[2] = slowAlpha * slowGravity[2] + (1 - slowAlpha) * z

        val nowMs = System.currentTimeMillis()
        gravityHistory.addLast(nowMs to slowGravity.copyOf())
        while (gravityHistory.size > GRAVITY_DRIFT_BUFFER_MAX) gravityHistory.removeFirst()

        val windowStart = nowMs - GRAVITY_DRIFT_WINDOW_MS
        val oldest = gravityHistory.firstOrNull { it.first >= windowStart } ?: return
        val (t0, g0) = oldest
        if (nowMs - t0 < GRAVITY_DRIFT_WINDOW_MS * 0.6) return // δεν έχουμε ακόμα αρκετά μεγάλο παράθυρο

        val mag0 = sqrt((g0[0] * g0[0] + g0[1] * g0[1] + g0[2] * g0[2]).toDouble())
        val mag1 = sqrt((slowGravity[0] * slowGravity[0] + slowGravity[1] * slowGravity[1] + slowGravity[2] * slowGravity[2]).toDouble())
        if (mag0 < 0.1 || mag1 < 0.1) return
        val dot = (g0[0] * slowGravity[0] + g0[1] * slowGravity[1] + g0[2] * slowGravity[2]) / (mag0 * mag1)
        val angleDeg = Math.toDegrees(acos(dot.coerceIn(-1.0, 1.0)))
        Log.d(TAG, "GRAVITY_DRIFT angleDeg=" + String.format("%.1f", angleDeg) + " (τελευταία " + (GRAVITY_DRIFT_WINDOW_MS / 1000) + "s, μόνο διαγνωστικό — 0.0=καθόλου αλλαγή στάσης)")
    }

    // ΝΕΟ: κοινή συνάρτηση (πριν ήταν διπλότυπη κρυμμένη μέσα στο processV2Shadow) — τώρα τροφοδοτεί ΚΑΙ
    // το νέο "God Mode" φρένο ανάγκης του v1 ΚΑΙ το v2 shadow, με ΑΚΡΙΒΩΣ τον ίδιο υπολογισμό.
    private fun computeGyroPenalty(): Double {
        return if (hasGyroscope && gyroBaselineRms > 0.0001) {
            val ratio = latestGyroRms / gyroBaselineRms
            ((ratio - V2_GYRO_HIGH_RATIO) / V2_GYRO_HIGH_RATIO).coerceIn(0.0, 1.0)
        } else 0.0
    }

    // ⚠️ ΠΑΡΑΓΩΓΙΚΟ ΜΟΝΟΠΑΤΙ (v1/legacy) — ΑΝΕΠΑΦΟ εκτός από μία κλήση στο processV2Shadow() στο τέλος.
    private fun processAccelSample(event: SensorEvent) {
        algoEventCount++
        val x = event.values[0]; val y = event.values[1]; val z = event.values[2]

        val hp: Double
        if (usingVerticalProjection) {
            if (!gravityInit) { gravity[0] = x; gravity[1] = y; gravity[2] = z; gravityInit = true }
            val alpha = 0.8f
            gravity[0] = alpha * gravity[0] + (1 - alpha) * x
            gravity[1] = alpha * gravity[1] + (1 - alpha) * y
            gravity[2] = alpha * gravity[2] + (1 - alpha) * z
            val gMag = sqrt((gravity[0] * gravity[0] + gravity[1] * gravity[1] + gravity[2] * gravity[2]).toDouble())
            val lx = x - gravity[0]; val ly = y - gravity[1]; val lz = z - gravity[2]
            val vertical = if (gMag > 0.1) (lx * gravity[0] + ly * gravity[1] + lz * gravity[2]) / gMag else 0.0
            // ΝΕΟ (καθετότητα, ΜΟΝΟ ΔΙΑΓΝΩΣΤΙΚΟ): τι ποσοστό της συνολικής τοπικής δύναμης ήταν πραγματικά
            // κάθετο (προς/από το έδαφος) αντί για πλάγιο/οριζόντιο. 1.0 = όλη η δύναμη κάθετη (τυπικό
            // πραγματικό βήμα), χαμηλότερο = μεγάλο μέρος της δύναμης ήταν πλάγιο (πιθανό χτύπημα από
            // ασυνήθιστη κατεύθυνση, π.χ. στο πίσω μέρος του κινητού).
            val localMag = sqrt((lx * lx + ly * ly + lz * lz).toDouble())
            lastVerticalityRatio = if (localMag > 0.01) (abs(vertical) / localMag).coerceIn(0.0, 1.0) else 1.0
            // ΝΕΟ (ησυχία ανάμεσα σε βήματα, ΜΟΝΟ διαγνωστικό): συσσωρεύεται σε ΚΑΘΕ δείγμα, όχι μόνο στα
            // χτυπήματα -- έτσι πιάνει την κίνηση ΑΝΑΜΕΣΑ σε βήματα, όχι μόνο τη στιγμή του χτυπήματος.
            interStepEnergySum += localMag
            interStepSampleCount++
            if (!vSmoothInit) { vSmooth = vertical; vSmoothInit = true }
            vSmooth = vSmooth * 0.7 + vertical * 0.3
            if (!trendInit) { trendSlow = vSmooth; trendInit = true }
            trendSlow = trendSlow * 0.97 + vSmooth * 0.03
            hp = vSmooth - trendSlow
        } else {
            val mag = sqrt((x * x + y * y + z * z).toDouble())
            if (!lowPassInit) { lowPassMag = mag; lowPassInit = true }
            lowPassMag = lowPassMag * 0.9 + mag * 0.1
            hp = mag - lowPassMag
        }

        val now = System.currentTimeMillis()

        val deadzone = 0.05
        val currentSign = when { hp > deadzone -> 1; hp < -deadzone -> -1; else -> lastSampleSign }
        if (lastSampleSign == -1 && currentSign == 1) { lastRisingZeroCrossMs = now }
        lastSampleSign = currentSign
        // ΝΕΟ: υπολογίζεται ΜΙΑ φορά εδώ (κοινή προεπεξεργασία σήματος, όπως η προβολή βαρύτητας/bandpass),
        // ώστε να χρησιμοποιείται με ΤΟΝ ΙΔΙΟ τρόπο ΚΑΙ από το v1 ΚΑΙ από το v2 shadow παρακάτω — δίκαιη
        // σύγκριση, όχι μόνο το v1 να έχει αυτή την άμυνα ενάντια σε απότομα artifacts χωρίς σωστό σχήμα.
        val hasProperWaveShape = (now - lastRisingZeroCrossMs) in 0..ZERO_CROSS_TO_PEAK_MAX_MS
        // ΝΕΟ ("God Mode"): υπολογίζεται ΜΙΑ φορά εδώ, κοινό για v1 και v2 — βλ. computeGyroPenalty().
        val gyroPenalty = computeGyroPenalty()

        ampEstimate = max(ampEstimate * 0.996, abs(hp))
        // ΔΙΟΡΘΩΘΗΚΕ (μετά από πραγματικό test): πολύ απαλά, πραγματικά βήματα έπεφταν ΚΑΤΩ από το 0.32 και
        // ΔΕΝ ανιχνεύονταν ΚΑΘΟΛΟΥ (καμία γραμμή καν στα logs). Χαμηλώθηκε μετρημένα σε 0.24 — αρκετό να
        // πιάσει πιο απαλά βήματα, χωρίς να ανοίξει υπερβολικά την πόρτα σε θόρυβο χειρισμού.
        val threshold = max(0.24, ampEstimate * 0.35)

        if (hp > threshold && !rising && (now - lastPeakTimeMs) > MIN_STEP_INTERVAL_MS) {
            rising = true
            val interval = if (lastPeakTimeMs == 0L) -1L else (now - lastPeakTimeMs)
            lastPeakTimeMs = now
            if (hasProperWaveShape) {
                recordAxisDirection(x, y, z) // ΝΕΟ: μόνο διαγνωστικό, βλ. σχόλιο στη συνάρτηση
                recordVerticality() // ΝΕΟ: μόνο διαγνωστικό, βλ. σχόλιο στη συνάρτηση
                recordGravityDrift(x, y, z) // ΝΕΟ: μόνο διαγνωστικό, βλ. σχόλιο στη συνάρτηση
                recordHorizontalOrientation() // ΝΕΟ: μόνο διαγνωστικό, βλ. σχόλιο στη συνάρτηση
                recordAmplitudeConsistency(hp) // ΝΕΟ: μόνο διαγνωστικό, βλ. σχόλιο στη συνάρτηση
                recordInterStepStillness() // ΝΕΟ: μόνο διαγνωστικό, βλ. σχόλιο στη συνάρτηση
                handleCandidatePeak(now, interval, hp, gyroPenalty)
            } else {
                Log.d(TAG, "processAccelSample: peak χωρίς καθαρό ανερχόμενο zero-crossing πριν από αυτό -> αγνοείται ως πιθανό artifact")
            }
        } else if (hp < -threshold * 0.3) {
            rising = false
        }

        // ΝΕΟ: v2 shadow — τρέχει ΠΑΝΤΑ παράλληλα, ανεξάρτητα από το αποτέλεσμα του v1 παραπάνω. Περνάμε
        // ΚΑΙ το κοινό hasProperWaveShape/gyroPenalty, ίδια είσοδος με το v1.
        processV2Shadow(now, hp, hasProperWaveShape, gyroPenalty)
    }

    // ⚠️ ΠΑΡΑΓΩΓΙΚΟ ΜΟΝΟΠΑΤΙ (v1). Η ΑΡΧΙΚΗ λογική ανίχνευσης (διάστημα/αναλογία/ένταση/σχήμα κύματος)
    // ΠΑΡΑΜΕΝΕΙ 100% ΑΝΕΠΑΦΗ. Το ΜΟΝΟ που προστέθηκε είναι το godModeShouldSuppressCredit() ΑΚΡΙΒΩΣ
    // πριν από κάθε creditOneStep() — ένα τελευταίο "φρένο ανάγκης" ενάντια σε παρατεταμένο, σκόπιμο
    // κούνημα χεριού, βασισμένο σε πραγματικά μετρημένα δεδομένα (βλ. σχόλιο στη συνάρτηση).
    // ΝΕΟ (μετά από πραγματικά τεστ): πόσα ΣΥΝΕΧΟΜΕΝΑ "λάθος" διαστήματα έχουμε δει πρόσφατα — χρειάζονται
    // 2 ΣΤΗ ΣΕΙΡΑ πριν μηδενίσουμε την πρόοδο, όχι 1. Ένα μεμονωμένο, λίγο πιο αργό/γρήγορο βήμα είναι
    // φυσιολογικό στο πραγματικό ανθρώπινο βάδισμα — δεν πρέπει να "σβήνει" όλη την ήδη-χτισμένη εμπιστοσύνη.
    private var consecutiveMisses = 0

    // ⚠️ ΠΑΡΑΓΩΓΙΚΟ ΜΟΝΟΠΑΤΙ (v1). Η ΒΑΣΙΚΗ λογική (διάστημα/αναλογία/ένταση/σχήμα κύματος) παραμένει ίδια.
    // ΝΕΟ: ανοχή σε ΜΕΜΟΝΩΜΕΝΟ λάθος διάστημα (hysteresis) — βλ. σχόλιο στο consecutiveMisses παραπάνω.
    // Αυτό διορθώνει το ακριβές, μετρημένο πρόβλημα "κάνω 10 βήματα, μετράει 5-6, μετά πηδάει ξαφνικά" —
    // η παλιά λογική μηδένιζε ΟΛΗ την πρόοδο σε κάθε μεμονωμένη φυσιολογική διακύμανση ρυθμού βαδίσματος.
    private fun handleCandidatePeak(now: Long, intervalFromPrevious: Long, amplitude: Double, gyroPenalty: Double) {
        val intervalInRange = intervalFromPrevious in MIN_STEP_INTERVAL_MS..MAX_STEP_INTERVAL_MS
        val ratioOk = if (lastIntervalMs <= 0L || intervalFromPrevious <= 0L) true else {
            val ratio = intervalFromPrevious.toDouble() / lastIntervalMs.toDouble()
            val biggerOverSmaller = if (ratio >= 1.0) ratio else 1.0 / ratio
            biggerOverSmaller <= MAX_INTERVAL_RATIO_CHANGE
        }
        val passesTimingChecks = intervalFromPrevious != -1L && intervalInRange && ratioOk

        if (isWalkingConfirmed) {
            if (passesTimingChecks) {
                consecutiveMisses = 0
                lastIntervalMs = intervalFromPrevious
                if (!godModeShouldSuppressCredit(gyroPenalty, amplitude)) creditOneStep(now)
            } else {
                consecutiveMisses++
                if (consecutiveMisses >= 2) {
                    // ΠΡΑΓΜΑΤΙΚΑ 2 στη σειρά ασυνεπή -> εύλογο να πιστέψουμε ότι σταμάτησε το περπάτημα.
                    isWalkingConfirmed = false
                    lastIntervalMs = -1L
                    consecutiveMisses = 0
                    pendingPeaks = mutableListOf(Triple(now, amplitude, gyroPenalty))
                }
                // ΝΕΟ: στο 1ο μεμονωμένο λάθος, ΔΕΝ μηδενίζουμε τίποτα — απλά αγνοούμε ΑΥΤΟ το χτύπημα
                // (δεν μετράει, αλλά ΔΕΝ χάνεται η ήδη επιβεβαιωμένη κατάσταση περπατήματος) και περιμένουμε
                // το επόμενο, συγκρίνοντάς το ΑΚΟΜΑ με το τελευταίο ΚΑΛΟ διάστημα (lastIntervalMs αμετάβλητο).
            }
            return
        }

        if (!passesTimingChecks) {
            consecutiveMisses++
            if (consecutiveMisses >= 2 || pendingPeaks.isEmpty()) {
                pendingPeaks = mutableListOf(Triple(now, amplitude, gyroPenalty))
                lastIntervalMs = -1L
                consecutiveMisses = 0
            }
            // ΝΕΟ: στο 1ο μεμονωμένο λάθος ΠΡΙΝ καν επιβεβαιωθεί περπάτημα, κρατάμε ό,τι έχουμε ήδη
            // συγκεντρώσει (pendingPeaks) αντί να τα πετάξουμε όλα — μειώνει τις άδικες καθυστερήσεις
            // στην αρχή κάθε περπατήματος.
            return
        }

        consecutiveMisses = 0
        lastIntervalMs = intervalFromPrevious
        pendingPeaks.add(Triple(now, amplitude, gyroPenalty))
        if (pendingPeaks.size >= REQUIRED_CONSECUTIVE_FOR_WALKING) {
            val amplitudes = pendingPeaks.map { it.second }
            val meanAmp = amplitudes.average()
            val variance = amplitudes.sumOf { (it - meanAmp) * (it - meanAmp) } / amplitudes.size
            val coeffOfVariation = if (meanAmp > 0.0001) sqrt(variance) / meanAmp else 0.0

            if (coeffOfVariation <= MAX_AMPLITUDE_COEFF_OF_VARIATION) {
                isWalkingConfirmed = true
                val toCredit = pendingPeaks.toList()
                pendingPeaks = mutableListOf()
                toCredit.forEach { (t, amp, gp) -> if (!godModeShouldSuppressCredit(gp, amp)) creditOneStep(t) }
            } else {
                pendingPeaks = mutableListOf(pendingPeaks.last())
            }
        }
    }

    // ============================================================================
    // "GOD MODE" — τελικό φρένο ανάγκης πάνω στο ΗΔΗ αξιόπιστο v1. ΔΕΝ αγγίζει καθόλου τη λογική
    // ανίχνευσης παραπάνω — μπαίνει ΜΟΝΟ ως τελευταίος έλεγχος, αφού το βήμα έχει ήδη εγκριθεί από
    // διάστημα/αναλογία/ένταση/σχήμα κύματος. Βασισμένο σε ΠΡΑΓΜΑΤΙΚΑ μετρημένα δεδομένα (χρονομετρημένα
    // τεστ): το γυροσκόπιο (με αργή, 20-δεύτερη βάση) έδειξε ξεκάθαρα υψηλότερη, σταθερή τιμή κατά τη
    // διάρκεια σκόπιου κουνήματος χεριού σε σχέση με πραγματικό περπάτημα/τρέξιμο. Ενεργοποιείται ΜΟΝΟ
    // όταν ΠΟΛΛΑ ΔΙΑΔΟΧΙΚΑ ήδη-εγκεκριμένα "βήματα" δείχνουν εξαιρετικά υψηλό γυροσκόπιο — ένα μεμονωμένο
    // τίναγμα ΠΟΤΕ δεν αρκεί. Το βαρόμετρο, όταν δείξει πραγματική μετακίνηση, ΠΑΝΤΑ υπερισχύει.
    // ============================================================================
    private val recentGyroPenalties = ArrayDeque<Double>()
    private val recentAmplitudes = ArrayDeque<Double>()

    private fun godModeShouldSuppressCredit(gyroPenalty: Double, amplitude: Double): Boolean {
        recentGyroPenalties.addLast(gyroPenalty)
        while (recentGyroPenalties.size > GODMODE_GYRO_WINDOW) recentGyroPenalties.removeFirst()
        recentAmplitudes.addLast(amplitude)
        while (recentAmplitudes.size > GODMODE_AMPLITUDE_WINDOW) recentAmplitudes.removeFirst()
        // ΝΕΟ (ΠΡΑΓΜΑΤΙΚΟ φρένο): τρίτο, ανεξάρτητο μονοπάτι — σχεδόν οριζόντιο κινητό για πολλά
        // συνεχόμενα "βήματα" (βλ. σχόλιο στη σταθερά GODMODE_HORIZONTAL_WINDOW).
        // ΝΕΟ: "άμεση διαφυγή" -- αν αυτή η μεμονωμένη τιμή δείχνει έστω και ελάχιστη κλίση, αδειάζουμε
        // αμέσως τη λίστα, ώστε να μη χρειαστεί να περιμένουμε τον μέσο όρο να πέσει σταδιακά.
        if (lastHorizontalRatio < GODMODE_HORIZONTAL_ESCAPE_THRESHOLD) recentHorizontalForGodMode.clear()
        recentHorizontalForGodMode.addLast(lastHorizontalRatio)
        while (recentHorizontalForGodMode.size > GODMODE_HORIZONTAL_WINDOW) recentHorizontalForGodMode.removeFirst()

        val gyroSuspicious = recentGyroPenalties.size >= GODMODE_GYRO_WINDOW &&
            recentGyroPenalties.average() >= GODMODE_GYRO_SUSPECT_THRESHOLD
        val amplitudeSuspicious = recentAmplitudes.size >= GODMODE_AMPLITUDE_WINDOW &&
            recentAmplitudes.average() >= GODMODE_AMPLITUDE_SUSPECT_THRESHOLD
        val horizontalSuspicious = recentHorizontalForGodMode.size >= GODMODE_HORIZONTAL_WINDOW &&
            recentHorizontalForGodMode.average() >= GODMODE_HORIZONTAL_SUSPECT_THRESHOLD

        if (!gyroSuspicious && !amplitudeSuspicious && !horizontalSuspicious) return false // κανένα από τα τρία ανεξάρτητα μονοπάτια δεν είναι ύποπτο

        // ΔΙΟΡΘΩΘΗΚΕ (μετά από πραγματικά logs): το βαρόμετρο ΑΦΑΙΡΕΘΗΚΕ από εδώ ως "διαφυγή" — real
        // δεδομένα έδειξαν ότι μεταβολές πίεσης 0.03-0.15 hPa (το κατώφλι "επιβεβαίωσης") εμφανίζονται
        // ΕΞΙΣΟΥ σε πραγματικό περπάτημα ΚΑΙ σε καθαρό κούνημα/θόρυβο σε επίπεδο έδαφος — δεν είναι
        // αξιόπιστο "τελικό λόγο". Έτσι, όποτε γυροσκόπιο Ή ένταση Ή οριζόντια στάση δείχνουν σταθερά
        // ύποπτα, ΤΩΡΑ μπλοκάρεται ΠΑΝΤΑ — το βαρόμετρο παραμένει μόνο διαγνωστικό (καταγράφεται στα logs).
        val baroTrend = v2BarometerTrend()
        Log.d(TAG, "GODMODE_SUPPRESS: gyroSuspicious=" + gyroSuspicious + " (avg=" + String.format("%.2f", if (recentGyroPenalties.isNotEmpty()) recentGyroPenalties.average() else 0.0) + ")" +
            " amplitudeSuspicious=" + amplitudeSuspicious + " (avg=" + String.format("%.2f", if (recentAmplitudes.isNotEmpty()) recentAmplitudes.average() else 0.0) + ")" +
            " horizontalSuspicious=" + horizontalSuspicious + " (avg=" + String.format("%.2f", if (recentHorizontalForGodMode.isNotEmpty()) recentHorizontalForGodMode.average() else 0.0) + ")" +
            " βαρόμετρο(μόνο διαγν.)=" + (if (baroTrend != null) String.format("%.4f", baroTrend) else "n/a") + " -> ΥΠΟΨΙΑ ΣΚΟΠΙΜΟΥ ΚΟΥΝΗΜΑΤΟΣ, το βήμα ΔΕΝ μετράει")
        // ΝΕΟ (ΜΟΝΟ ΔΙΑΓΝΩΣΤΙΚΟ — καμία επίδραση σε καμία απόφαση/λογική, απλή επιπλέον γραμμή log):
        // καταγράφει το ΩΜΟ διάνυσμα gravity[] (x,y,z) και το horizontalRatio τη στιγμή του suppress, για
        // να φανεί αν πρόκειται για πραγματική φυσική κλίση του κινητού ή κάτι άλλο. ΔΕΝ διαβάζει/γράφει
        // τίποτα που χρησιμοποιεί η godModeShouldSuppressCredit() πιο πάνω — μόνο print.
        Log.d(TAG, "GODMODE_SUPPRESS_RAW_GRAVITY: gravity=[" + String.format("%.3f", gravity[0]) + ", " +
            String.format("%.3f", gravity[1]) + ", " + String.format("%.3f", gravity[2]) + "] lastHorizontalRatio=" +
            String.format("%.3f", lastHorizontalRatio) + " (μόνο διαγνωστικό)")
        return true
    }

    private fun creditOneStep(atTimeMs: Long) {
        internalStepCount++
        // ΝΕΟ: μόνιμη καταγραφή ΚΑΘΕ πίστωσης βήματος, ανεξάρτητα από το αν υπάρχει ζωντανός JS listener
        // να το ακούσει αυτή τη στιγμή — βλ. πλήρες σχόλιο στο KEY_PENDING_UNACKED_STEPS στο companion
        // object. Αυτό ΔΕΝ επηρεάζει καθόλου το ίδιο το notifyListeners() παρακάτω ή τον αλγόριθμο.
        try {
            val prefs = context.getSharedPreferences(CLOSED_APP_PREFS_NAME, android.content.Context.MODE_PRIVATE)
            val current = prefs.getInt(KEY_PENDING_UNACKED_STEPS, 0)
            prefs.edit().putInt(KEY_PENDING_UNACKED_STEPS, current + 1).apply()
        } catch (e: Exception) { /* μη κρίσιμο — δεύτερος μηχανισμός ασφαλείας, δεν αγγίζει το God Mode */ }
        // ΝΕΟ (phase-correlation, ΜΟΝΟ διαγνωστικό) — καλείται ΕΔΩ, ΜΕΤΑ την πίστωση, άρα ΔΕΝ μπορεί ποτέ
        // να εμποδίσει ή να ακυρώσει το ήδη πιστωμένο βήμα.
        recordPhaseCorrelation(atTimeMs)
        val data = JSObject()
        data.put("totalSteps", internalStepCount.toDouble())
        notifyListeners("stepCounterUpdate", data)
        notifyListeners("stepDetectorEvent", JSObject())
        if (internalStepCount % 10 == 0L) {
            val elapsedSec = (System.currentTimeMillis() - v2SessionStartTimeMs) / 1000.0
            Log.d(TAG, "creditOneStep: βήμα #" + internalStepCount + " t=" + String.format("%.1f", elapsedSec) + "s (events επεξεργασμένα=" + algoEventCount + ")")
        }
        // ΝΕΟ (5/11, ζητήθηκε ρητά): ανανεώνει το widget ΑΠΕΥΘΕΙΑΣ από εδώ, ανεξάρτητα από το αν υπάρχει
        // ζωντανό JS/WebView να ακούσει το notifyListeners() παραπάνω -> το creditOneStep() καλείται για
        // ΚΑΘΕ πιστωμένο βήμα, είτε η εφαρμογή είναι ανοιχτή είτε ΕΝΤΕΛΩΣ κλειστή, αφού ο ίδιος ο
        // αλγόριθμος/God Mode τρέχει ήδη ανεξάρτητα μέσα στο FytraStepForegroundService. ΔΕΝ διαβάζει,
        // ΔΕΝ αλλάζει και ΔΕΝ αγγίζει ΤΙΠΟΤΑ από το ήδη εγκεκριμένο βήμα/αλγόριθμο — απλά ΔΙΑΒΑΖΕΙ το ΗΔΗ
        // υπολογισμένο αποτέλεσμα (internalStepCount, ίδιο ΑΚΡΙΒΩΣ πεδίο με το data.put παραπάνω) και το
        // γράφει στο ΙΔΙΟ "display cache" SharedPreferences που ήδη γεμίζει το updateWidgetData() από το JS.
        pushWidgetUpdateFromNativeCredit()
    }

    private fun pushWidgetUpdateFromNativeCredit() {
        try {
            val now = System.currentTimeMillis()
            if (now - lastNativeWidgetPushMs < NATIVE_WIDGET_PUSH_MIN_INTERVAL_MS) return
            lastNativeWidgetPushMs = now

            // ΔΙΟΡΘΩΣΗ (bug report 5/11 -- "ούτε μετράει με κλειστή εφαρμογή"): το Capacitor Plugin.context
            // είναι συχνά δεμένο με το Activity (MainActivity), όχι με το process -> μόλις ο χρήστης κλείσει
            // ΤΕΛΕΙΩΣ την εφαρμογή (swipe-away) το Activity καταστρέφεται ΑΛΛΑ το ίδιο Plugin instance
            // συνεχίζει να τρέχει (άρα και το creditOneStep() παρακάτω), κρατώντας όμως ένα ΗΔΗ-πεθαμένο
            // Activity context. Το SharedPreferences read/write φαίνεται να δουλεύει ΑΚΟΜΑ και με πεθαμένο
            // Activity context (γι' αυτό δούλευε ήδη το KEY_PENDING_UNACKED_STEPS), αλλά το sendBroadcast()
            // μέσα στο requestWidgetUpdate() πιθανότατα όχι -> χρησιμοποιούμε ΕΔΩ ρητά το applicationContext
            // (δεμένο με το process, ΠΟΤΕ δεν "πεθαίνει" όσο ζει το FytraStepForegroundService) παντού.
            val appCtx = context.applicationContext ?: context

            val closedAppPrefs = appCtx.getSharedPreferences(CLOSED_APP_PREFS_NAME, android.content.Context.MODE_PRIVATE)
            val todayKey = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
            val baselineDayKey = closedAppPrefs.getString(KEY_DAILY_BASELINE_DAYKEY, "") ?: ""
            val baselineSteps = closedAppPrefs.getInt(KEY_DAILY_BASELINE_STEPS, 0)
            // ΔΙΟΡΘΩΣΗ ΔΙΠΛΗΣ ΜΕΤΡΗΣΗΣ (βλ. πλήρες σχόλιο στη δήλωση baselineSnapshotStepCount): το
            // baselineSteps ΗΔΗ περιλαμβάνει όλα τα βήματα του session μέχρι το τελευταίο saveDailyBaselineNative
            // -- προσθέτουμε ΜΟΝΟ τη ΔΙΑΦΟΡΑ (νέα βήματα) από το στιγμιότυπο εκείνης της στιγμής, ΠΟΤΕ
            // ολόκληρο το internalStepCount (που θα το μέτραγε ΔΙΠΛΑ). Αν baselineSnapshotStepCount >
            // internalStepCount (π.χ. μόλις ξεκίνησε νέο session πριν προλάβει κανένα saveDailyBaselineNative),
            // η διαφορά clamp-άρεται σε 0 -- ασφαλές, το JS θα το συγχρονίσει σωστά μέσα σε δευτερόλεπτα όπως
            // και πριν. Αν το αποθηκευμένο baseline είναι από ΠΡΟΗΓΟΥΜΕΝΗ μέρα (π.χ. δεν έχει ακόμα τρέξει το
            // μεσονύκτιο rollover), δεν το προσθέτουμε -- μετράμε ΜΟΝΟ ό,τι πιστώθηκε στο τρέχον session.
            val deltaSinceBaseline = (internalStepCount - baselineSnapshotStepCount).coerceAtLeast(0L)
            val totalToday = if (baselineDayKey == todayKey) baselineSteps + deltaSinceBaseline else internalStepCount

            val widgetPrefs = appCtx.getSharedPreferences(FytraStepsWidgetProvider.WIDGET_PREFS_NAME, android.content.Context.MODE_PRIVATE)
            // ΙΔΙΑ σταθερά με το KCAL_PER_STEP στο index.html (0.04) -- μετατροπή, καμία επίδραση στον
            // μετρητή βημάτων. Για km χρησιμοποιούμε τον τελευταίο γνωστό, εξατομικευμένο διασκελισμό που
            // έστειλε το JS (βλ. KEY_WIDGET_STRIDE_M) -- fallback στο προεπιλεγμένο 0.75m αν δεν έχει σταλεί
            // ποτέ ακόμα (π.χ. πρώτη εγκατάσταση πριν ανοίξει ποτέ η εφαρμογή).
            val strideM = widgetPrefs.getFloat(FytraStepsWidgetProvider.KEY_WIDGET_STRIDE_M, 0.75f)
            val kcalVal = Math.round(totalToday * 0.04).toInt()
            val kmVal = (totalToday * strideM) / 1000.0
            // ΣΗΜΕΙΩΣΗ: ΔΕΝ γράφουμε εδώ το KEY_WIDGET_GOAL -- αυτό ενημερώνεται ΜΟΝΟ από το JS
            // (updateWidgetData όταν υπάρχει ζωντανό WebView), το native side απλά το διαβάζει.
            // ΔΙΟΡΘΩΣΗ (8/11, βλ. πλήρες σχόλιο στον ορισμό του writeWidgetDisplayCacheGuarded): αυτό ΕΔΩ
            // είναι το native/αυθεντικό path (η πηγή-αλήθεια) -- trustFully=true, ώστε να ΜΗΝ μπλοκάρεται
            // ΠΟΤΕ από ένα παλιό, ενδεχομένως λανθασμένα ψηλό cache.
            writeWidgetDisplayCacheGuarded(appCtx, totalToday.toInt(), kcalVal, kmVal.toFloat(), trustFully = true)
            Log.d(TAG, "pushWidgetUpdateFromNativeCredit: ΟΚ, totalToday=$totalToday kcal=$kcalVal km=" + String.format("%.2f", kmVal))
        } catch (e: Exception) {
            Log.d(TAG, "pushWidgetUpdateFromNativeCredit ΕΣΚΑΣΕ: " + e.javaClass.simpleName + ": " + e.message)
        }
    }

    // ΝΕΟ (ΔΙΟΡΘΩΣΗ BUG, "μόλις ανοίξω την εφαρμογή μηδενίζει το widget σε όλα μέχρι να περπατήσω ξανά"):
    // κοινός, φρουρούμενος (guarded) τρόπος γραφής στο widget "display cache", χρησιμοποιείται ΚΑΙ από το
    // updateWidgetData() (JS path) ΚΑΙ από το pushWidgetUpdateFromNativeCredit() (native-only path) παραπάνω.
    // Αιτία του bug: όταν ανοίγει η εφαρμογή, το ΠΡΩΤΟ renderSteps() (index.html, μέσα στο enterApp()) τρέχει
    // ΠΡΙΝ ολοκληρωθεί το ασύγχρονο checkClosedAppSteps() που ανακτά τα βήματα της κλειστής περιόδου -> αυτό
    // το πρώτο κάλεσμα έστελνε προσωρινά ένα χαμηλότερο/μηδενικό "total" (dailyBaseline ακόμα 0 ή παλιό +
    // steps=0) πάνω από την ήδη σωστή τιμή που είχε ήδη γράψει το native creditOneStep() όσο η εφαρμογή ήταν
    // κλειστή. ΛΥΣΗ (ίδιο ΑΚΡΙΒΩΣ πνεύμα με το "ΠΟΤΕ δεν μειώνει" self-heal που υπάρχει ήδη στο index.html):
    // μέσα στην ΙΔΙΑ ημερολογιακή μέρα, μια νέα τιμή βημάτων ΠΟΤΕ δεν επιτρέπεται να είναι μικρότερη από την
    // ήδη αποθηκευμένη -- αγνοείται σιωπηλά (το widget απλά κρατάει την τελευταία σωστή τιμή μέχρι το JS να
    // προλάβει). Σε ΝΕΑ μέρα (dayKey άλλαξε) επιτρέπεται πάντα η νέα τιμή, ΑΚΟΜΑ και μηδέν, ώστε ο καθημερινός
    // μηδενισμός να δουλεύει κανονικά. ΚΑΜΙΑ επίδραση στο God Mode/v1/v2 filter -- καθαρά φρουρός εγγραφής σε
    // ένα display-only cache.
    private fun writeWidgetDisplayCacheGuarded(appCtx: android.content.Context, newSteps: Int, newKcal: Int, newKm: Float, trustFully: Boolean = false) {
        try {
            val prefs = appCtx.getSharedPreferences(FytraStepsWidgetProvider.WIDGET_PREFS_NAME, android.content.Context.MODE_PRIVATE)
            val todayKey = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
            val storedDayKey = prefs.getString(FytraStepsWidgetProvider.KEY_WIDGET_DAYKEY, "") ?: ""
            val storedSteps = prefs.getInt(FytraStepsWidgetProvider.KEY_WIDGET_STEPS, 0)
            val isNewDay = storedDayKey != todayKey
            // ΔΙΟΡΘΩΣΗ ΠΡΑΓΜΑΤΙΚΟΥ BUG (ζητήθηκε ρητά, 8/11 -- "το widget έμεινε κολλημένο σε λάθος, ψηλότερο
            // αριθμό και δεν συγχρονιζόταν πλέον με τα πραγματικά βήματα"): ο φρουρός "ΠΟΤΕ δεν μειώνει"
            // υπήρχε για να προστατεύσει ΑΠΟ ΤΟ JS path (updateWidgetData) -- συγκεκριμένα από το πρώτο,
            // πρόωρο renderSteps() που τρέχει ΠΡΙΝ ολοκληρωθεί το checkClosedAppSteps() -- να ΜΗΝ γράψει μια
            // προσωρινά χαμηλότερη τιμή ΠΑΝΩ από μια ήδη σωστή. Όμως εφαρμοζόταν ΚΑΙ στο native path
            // (pushWidgetUpdateFromNativeCredit) -- την ΙΔΙΑ την πηγή-αλήθεια, τον ζωντανό αλγόριθμο που
            // τρέχει συνεχώς. Αν το cache "παγώσει" ΚΑΠΟΤΕ σε μια ψηλότερη τιμή (π.χ. από δοκιμαστικά
            // κλικ "+1 βήμα", ή οποιαδήποτε στιγμιαία ασυνέπεια), ο φρουρός μπλόκαρε ΜΟΝΙΜΑ -- για ΟΛΗ την
            // υπόλοιπη μέρα -- κάθε επόμενη, σωστή ενημέρωση από τον πραγματικό αλγόριθμο, αφού αυτή ήταν
            // πάντα "χαμηλότερη" από το παγωμένο νούμερο. ΔΙΟΡΘΩΣΗ: όταν trustFully=true (καλείται ΜΟΝΟ από
            // το native/αυθεντικό path, ΠΟΤΕ από το JS path), ο φρουρός ΔΕΝ εφαρμόζεται καθόλου -- η
            // πηγή-αλήθεια γράφει πάντα ό,τι υπολογίσει, χωρίς να μπλοκάρεται από παλιό cache. ΚΑΜΙΑ αλλαγή
            // στον ίδιο τον υπολογισμό/αλγόριθμο -- μόνο στο ΠΟΤΕ επιτρέπεται η εγγραφή στο display cache.
            if (!trustFully && !isNewDay && newSteps < storedSteps) {
                // Αγνοούμε την πρόωρη/χαμηλότερη τιμή -- κρατάμε ό,τι ήδη δείχνει το widget.
                Log.d(TAG, "writeWidgetDisplayCacheGuarded: ΑΓΝΟΗΘΗΚΕ χαμηλότερη τιμή ($newSteps < $storedSteps, ίδια μέρα)")
                return
            }
            prefs.edit()
                .putInt(FytraStepsWidgetProvider.KEY_WIDGET_STEPS, newSteps)
                .putInt(FytraStepsWidgetProvider.KEY_WIDGET_KCAL, newKcal)
                .putFloat(FytraStepsWidgetProvider.KEY_WIDGET_KM, newKm)
                .putString(FytraStepsWidgetProvider.KEY_WIDGET_DAYKEY, todayKey)
                .putLong(FytraStepsWidgetProvider.KEY_WIDGET_UPDATED_TS, System.currentTimeMillis())
                .apply()
            FytraStepsWidgetProvider.requestWidgetUpdate(appCtx)
        } catch (e: Exception) {
            Log.d(TAG, "writeWidgetDisplayCacheGuarded ΕΣΚΑΣΕ: " + e.javaClass.simpleName + ": " + e.message)
        }
    }

    // ============================================================================
    // FYTRA STEP ENGINE v2 — SHADOW MODE. Τίποτα εδώ δεν καλεί notifyListeners ούτε αγγίζει internalStepCount.
    // ============================================================================

    // ΝΕΟ: υπολογίζει την καθαρή μεταβολή πίεσης (hPa) μέσα στο πρόσφατο παράθυρο (V2_BAROMETER_TREND_WINDOW_MS).
    // Θετική τιμή = η πίεση ΜΕΙΩΘΗΚΕ (συνήθως σημαίνει ότι το κινητό ΑΝΕΒΗΚΕ σε ύψος) και αντίστροφα.
    // Επιστρέφει null αν δεν υπάρχει βαρόμετρο ή δεν υπάρχουν αρκετά δεδομένα ακόμα — ΔΙΑΓΝΩΣΤΙΚΟ ΜΟΝΟ,
    // δεν αποφασίζει τίποτα από μόνο του προς το παρόν.
    private fun v2BarometerTrend(): Double? {
        if (!hasBarometer || barometerHistory.size < 3) return null
        val nowMs = System.currentTimeMillis()
        val windowStart = nowMs - V2_BAROMETER_TREND_WINDOW_MS
        val inWindow = barometerHistory.filter { it.first >= windowStart }
        if (inWindow.size < 3) return null
        val first = inWindow.first().second
        val last = inWindow.last().second
        return (first - last).toDouble()
    }

    private fun v2PushSample(value: Double) {
        v2SignalBuffer[v2SignalBufferHead] = value
        v2SignalBufferHead = (v2SignalBufferHead + 1) % v2SignalBuffer.size
        if (v2SignalBufferCount < v2SignalBuffer.size) v2SignalBufferCount++
    }

    private fun v2GetRecentWindow(): DoubleArray {
        val n = min(v2RingBufferSize, v2SignalBufferCount)
        val out = DoubleArray(n)
        for (i in 0 until n) {
            val idx = (v2SignalBufferHead - n + i + v2SignalBuffer.size) % v2SignalBuffer.size
            out[i] = v2SignalBuffer[idx]
        }
        return out
    }

    // Robust στατιστικές (median + MAD) — πιο ανθεκτικό σε ένα μεμονωμένο ακραίο τίναγμα από ένα EMA.
    private fun v2RobustThreshold(window: DoubleArray): Double {
        if (window.isEmpty()) return V2_MIN_THRESHOLD
        val absVals = DoubleArray(window.size) { abs(window[it]) }
        absVals.sort()
        val median = absVals[absVals.size / 2]
        val deviations = DoubleArray(absVals.size) { abs(absVals[it] - median) }
        deviations.sort()
        val mad = deviations[deviations.size / 2]
        val t = median + V2_MEDIAN_MAD_K * mad
        return t.coerceIn(V2_MIN_THRESHOLD, V2_MAX_THRESHOLD)
    }

    // Autocorrelation: "υπάρχει σταθερή περιοδικότητα σαν βάδισμα εδώ μέσα;" — επιστρέφει (score[0..1], periodMs)
    private fun v2ComputePeriodicity(window: DoubleArray): Pair<Double, Long> {
        if (window.size < V2_MIN_BUFFER_SAMPLES || estimatedSampleIntervalMs <= 0) return Pair(0.0, 0L)
        val mean = window.average()
        val centered = DoubleArray(window.size) { window[it] - mean }
        val energy0 = centered.sumOf { it * it }
        if (energy0 < 1e-6) return Pair(0.0, 0L)

        val minLag = max(1, (V2_AUTOCORR_MIN_LAG_SEC * 1000.0 / estimatedSampleIntervalMs).toInt())
        val maxLag = min(centered.size - 1, (V2_AUTOCORR_MAX_LAG_SEC * 1000.0 / estimatedSampleIntervalMs).toInt())
        if (maxLag <= minLag) return Pair(0.0, 0L)

        var bestLag = -1
        var bestCorr = 0.0
        for (lag in minLag..maxLag) {
            var sum = 0.0
            for (i in 0 until centered.size - lag) sum += centered[i] * centered[i + lag]
            val normalized = sum / energy0
            if (normalized > bestCorr) { bestCorr = normalized; bestLag = lag }
        }
        if (bestLag < 0) return Pair(0.0, 0L)
        val periodMs = (bestLag * estimatedSampleIntervalMs).toLong()
        return Pair(bestCorr.coerceIn(0.0, 1.0), periodMs)
    }

    private fun processV2Shadow(now: Long, hp: Double, hasProperWaveShape: Boolean, gyroPenalty: Double) {
        v2PushSample(hp)
        v2SamplesSinceAutocorr++
        val window = v2GetRecentWindow()

        if (v2SamplesSinceAutocorr >= V2_AUTOCORR_RECOMPUTE_EVERY_N) {
            v2SamplesSinceAutocorr = 0
            val (periodicity, periodMs) = v2ComputePeriodicity(window)
            v2LastPeriodicityScore = periodicity
            v2LastDominantPeriodMs = periodMs
        }

        val threshold = v2RobustThreshold(window)

        if (hp > threshold && !v2Rising && (now - v2LastPeakTimeMs) > V2_MIN_STEP_INTERVAL_MS) {
            v2Rising = true
            val interval = if (v2LastPeakTimeMs == 0L) -1L else (now - v2LastPeakTimeMs)
            v2LastPeakTimeMs = now
            // ΝΕΟ: κατά την "περίοδο χάρης" μετά το start(), οι βάσεις (gyro baseline κ.λπ.) ακόμα
            // προσαρμόζονται από τη γενική αρχική τιμή στο πραγματικό ήσυχο επίπεδο -> αγνοούμε υποψήφια
            // χτυπήματα εντελώς εδώ (δεν μπαίνουν καν στο pending buffer), ώστε να μην ξεκινήσει ποτέ
            // "επιβεβαιωμένο περπάτημα" πάνω σε ψευδή δεδομένα προσαρμογής.
            // ΝΕΟ: προστέθηκε ΚΑΙ το κοινό hasProperWaveShape -> το v2 είχε ξεχαστεί χωρίς αυτή την άμυνα
            // ενάντια σε απότομα, "artifact" χτυπήματα χωρίς καθαρό σχήμα κύματος. Τώρα ίδια μεταχείριση με v1.
            if (now - v2SessionStartTimeMs >= V2_STARTUP_GRACE_PERIOD_MS && hasProperWaveShape) {
                v2HandleCandidatePeak(now, interval, hp, gyroPenalty)
            } else if (!hasProperWaveShape) {
                Log.d(TAG, "processV2Shadow: peak χωρίς καθαρό ανερχόμενο zero-crossing -> αγνοείται (ίδια άμυνα με v1)")
            }
        } else if (hp < -threshold * 0.3) {
            v2Rising = false
        }
    }

    private fun v2HandleCandidatePeak(now: Long, intervalFromPrevious: Long, amplitude: Double, gyroPenalty: Double) {
        // ΝΕΟ: πλήρης καταγραφή ΚΑΘΕ υποψήφιου χτυπήματος (όχι μόνο απορρίψεις) — το "σφουγγάρι" δεδομένων
        // για τη χειροκίνητη βαθμονόμηση. Ο χρόνος (elapsedSec) είναι σε δευτερόλεπτα από την εκκίνηση της
        // καταμέτρησης, ώστε να αντιστοιχεί ΑΚΡΙΒΩΣ με το ορατό χρονόμετρο στην οθόνη (⏱ mm:ss).
        val elapsedSec = (now - v2SessionStartTimeMs) / 1000.0
        Log.d(TAG, "V2_CANDIDATE t=" + String.format("%.1f", elapsedSec) + "s amplitude=" + String.format("%.2f", amplitude) +
            " interval=" + intervalFromPrevious + "ms periodicity=" + String.format("%.2f", v2LastPeriodicityScore) +
            " gyroPenalty=" + String.format("%.2f", gyroPenalty))
        val intervalInRange = intervalFromPrevious in V2_MIN_STEP_INTERVAL_MS..V2_MAX_STEP_INTERVAL_MS
        val ratioOk = if (v2LastIntervalMs <= 0L || intervalFromPrevious <= 0L) true else {
            val ratio = intervalFromPrevious.toDouble() / v2LastIntervalMs.toDouble()
            val biggerOverSmaller = if (ratio >= 1.0) ratio else 1.0 / ratio
            biggerOverSmaller <= V2_MAX_INTERVAL_RATIO_CHANGE
        }
        // ΝΕΟ: ΣΤΑΘΜΙΣΜΕΝΗ ΒΑΘΜΟΛΟΓΙΑ αντί για "περιοδικότητα ΚΑΙ γυροσκόπιο πρέπει ΚΑΙ ΤΑ ΔΥΟ να περάσουν".
        // Ένα αδύναμο σήμα σε ΕΝΑ εργαλείο δεν απορρίπτει πλέον αυτόματα — προστίθενται σταθμισμένα.
        // Το διάστημα/αναλογία ΠΑΡΑΜΕΝΟΥΝ απόλυτες πύλες (πάνω), όπως και πριν.
        val gyroFriendliness = (1.0 - gyroPenalty).coerceIn(0.0, 1.0)
        val walkConfidence = v2LastPeriodicityScore.coerceIn(0.0, 1.0) * V2_WEIGHT_PERIODICITY + gyroFriendliness * V2_WEIGHT_GYRO
        val confidenceOk = walkConfidence >= V2_MIN_WALK_CONFIDENCE
        val passesTimingChecks = intervalFromPrevious != -1L && intervalInRange && ratioOk && confidenceOk

        // ΝΕΟ: διαγνωστικό — δείχνει ΑΚΡΙΒΩΣ ποιος έλεγχος απέρριψε το χτύπημα, όταν δεν είμαστε ήδη σε
        // επιβεβαιωμένο περπάτημα. Χωρίς αυτό, ένα αποτυχημένο shadow test (όπως το πρώτο) είναι "μαύρο κουτί".
        if (!v2IsWalkingConfirmed && !passesTimingChecks) {
            v2RejectLogCounter++
            if (v2RejectLogCounter % 8 == 0L) {
                Log.d(TAG, "V2_REJECT t=" + String.format("%.1f", elapsedSec) + "s interval=" + intervalFromPrevious + "ms inRange=" + intervalInRange +
                    " ratioOk=" + ratioOk + " walkConfidence=" + String.format("%.2f", walkConfidence) + "(ok=" + confidenceOk + ", min=" + V2_MIN_WALK_CONFIDENCE + ")" +
                    " periodicity=" + String.format("%.2f", v2LastPeriodicityScore) + " gyroPenalty=" + String.format("%.2f", gyroPenalty))
            }
        }

        if (v2IsWalkingConfirmed) {
            if (passesTimingChecks) {
                v2LastIntervalMs = intervalFromPrevious
                v2CreditOneStep()
            } else {
                v2IsWalkingConfirmed = false
                v2LastIntervalMs = -1L
                v2PendingPeaks = mutableListOf(now to amplitude)
            }
            return
        }

        if (!passesTimingChecks) {
            v2PendingPeaks = mutableListOf(now to amplitude)
            v2LastIntervalMs = -1L
            return
        }

        v2LastIntervalMs = intervalFromPrevious
        v2PendingPeaks.add(now to amplitude)
        if (v2PendingPeaks.size >= V2_REQUIRED_CONSECUTIVE) {
            val amplitudes = v2PendingPeaks.map { it.second }
            val meanAmp = amplitudes.average()
            val variance = amplitudes.sumOf { (it - meanAmp) * (it - meanAmp) } / amplitudes.size
            val coeffOfVariation = if (meanAmp > 0.0001) sqrt(variance) / meanAmp else 0.0

            if (coeffOfVariation <= MAX_AMPLITUDE_COEFF_OF_VARIATION) {
                v2IsWalkingConfirmed = true
                val toCredit = v2PendingPeaks.size
                v2PendingPeaks = mutableListOf()
                // ΝΕΟ: ΤΩΡΑ ακριβώς που επιβεβαιώνεται μια ΟΜΑΔΑ βημάτων -> καταγράφουμε την τάση πίεσης
                // του βαρομέτρου ως ΤΕΛΙΚΟ, ΔΙΑΓΝΩΣΤΙΚΟ επιβεβαιωτή (shadow μόνο, δεν αποφασίζει ακόμα τίποτα).
                val baroTrend = v2BarometerTrend()
                Log.d(TAG, "V2_BOUT_CONFIRMED t=" + String.format("%.1f", (now - v2SessionStartTimeMs) / 1000.0) + "s steps=" + toCredit +
                    " baroTrendHpa=" + (if (baroTrend != null) String.format("%.4f", baroTrend) else "n/a (χωρίς βαρόμετρο/δεδομένα)"))
                repeat(toCredit) { v2CreditOneStep() }
            } else {
                v2PendingPeaks = mutableListOf(v2PendingPeaks.last())
            }
        }
    }

    private fun v2CreditOneStep() {
        v2InternalStepCount++
        if (v2InternalStepCount % V2_LOG_EVERY_N_LEGACY_STEPS == 0L || internalStepCount % V2_LOG_EVERY_N_LEGACY_STEPS == 0L) {
            val elapsedSec = (System.currentTimeMillis() - v2SessionStartTimeMs) / 1000.0
            val baroTrend = v2BarometerTrend()
            Log.d(TAG, "V2_SHADOW_COMPARE t=" + String.format("%.1f", elapsedSec) + "s legacySteps=" + internalStepCount + " v2Steps=" + v2InternalStepCount +
                " diff=" + (v2InternalStepCount - internalStepCount) +
                " estimatedHz=" + String.format("%.1f", if (estimatedSampleIntervalMs > 0) 1000.0 / estimatedSampleIntervalMs else 0.0) +
                " periodicity=" + String.format("%.2f", v2LastPeriodicityScore) +
                " dominantPeriodMs=" + v2LastDominantPeriodMs +
                " gyroRms=" + String.format("%.3f", latestGyroRms) + " gyroBaseline=" + String.format("%.3f", gyroBaselineRms) +
                " baroTrendHpa=" + (if (baroTrend != null) String.format("%.4f", baroTrend) else "n/a"))
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
