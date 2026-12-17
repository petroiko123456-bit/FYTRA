package com.fytra.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

// ============================================================================
// FytraMidnightSnapshotReceiver
// ----------------------------------------------------------------------------
// ΝΕΟ (Σενάριο Γ — ζητήθηκε ρητά: "να μοιράζει τα βήματα στις σωστές μέρες, ακόμα κι
// αν ήταν κλειστό το κινητό ΠΟΛΛΕΣ μέρες και χωρίς wifi"). Αυτός ο receiver ΔΕΝ
// χρειάζεται καμία ζωντανή διεργασία/WebView/JS της εφαρμογής — τον ενεργοποιεί
// απευθείας το ίδιο το Android (AlarmManager / BOOT_COMPLETED), ΑΚΟΜΑ ΚΙ ΑΝ η
// εφαρμογή είναι ΕΝΤΕΛΩΣ κλειστή, αρκεί η συσκευή να έχει μπαταρία/να είναι αναμμένη.
//
// ΚΡΙΣΙΜΟ / ΑΠΑΡΑΒΑΤΟΣ ΟΡΟΣ (όπως και το FytraStepForegroundService.kt): αυτό το
// αρχείο ΔΕΝ αγγίζει, ΔΕΝ εισάγει και ΔΕΝ καλεί καμία συνάρτηση από το God Mode/v1/v2
// filter μέσα στο FytraStepCounterPlugin.kt. Διαβάζει ΜΟΝΟ τον ανεξάρτητο hardware
// TYPE_STEP_COUNTER αισθητήρα (το ίδιο, ήδη υπάρχον, απομονωμένο "Σενάριο Β" side-
// channel) και γράφει σε ΔΙΚΑ ΤΟΥ, ξεχωριστά κλειδιά SharedPreferences
// (DAILY_SNAPSHOT_KEY_PREFIX) — καμία επίδραση στη ζωντανή μέτρηση βημάτων.
//
// ΠΕΡΙΟΡΙΣΜΟΣ (ΕΙΛΙΚΡΙΝΗΣ, ίδιος με το ήδη υπάρχον checkClosedAppSteps()): ο
// TYPE_STEP_COUNTER αισθητήρας σε ΚΑΠΟΙΕΣ συσκευές/OEM ενημερώνει μόνο "on-change"
// (δεν απαντά καθόλου αν δεν γίνει ΚΑΝΕΝΑ νέο βήμα μέσα στο μικρό χρονικό παράθυρο
// που περιμένουμε) — στην πράξη οι περισσότερες συσκευές επαναλαμβάνουν αμέσως την
// τρέχουσα τιμή μόλις εγγραφεί νέος listener, το ίδιο ακριβώς στο οποίο βασίζεται ήδη
// το checkClosedAppSteps(). Αν για κάποια συγκεκριμένη νύχτα ο αισθητήρας δεν απαντήσει
// καθόλου, απλά ΔΕΝ θα υπάρχει στιγμιότυπο για εκείνη τη μέρα — ΚΑΝΕΝΑ βήμα δεν χάνεται,
// το JS απλά πέφτει πίσω στην παλιότερη, λιγότερο ακριβή μέθοδο (ενιαίο άθροισμα) μόνο
// για το κομμάτι που δεν μπορεί να διαιρεθεί σωστά.
//
// ΜΕΤΡΙΑΣΜΟΣ (ΝΕΟ): κάθε registerListener() συνοδεύεται τώρα από εγγραφή ΜΕ batching
// (maxReportLatencyUs=Int.MAX_VALUE) + άμεσο flush(), ώστε σε συσκευές που κρατούν
// «παγωμένη» μια τιμή σε αναμονή να μας δοθεί αμέσως, χωρίς να χρειαστεί πραγματικό νέο
// βήμα. ΔΕΝ εγγυάται επιτυχία σε κάθε συσκευή/νύχτα — αν δεν υπάρχει καμία τιμή σε
// αναμονή στο buffer, το flush() απλά δεν κάνει τίποτα και η λογική πέφτει στο ίδιο
// ασφαλές timeout/fallback όπως πριν.
//
// Χρησιμοποιεί setAndAllowWhileIdle (βλ. FytraStepCounterPlugin.scheduleMidnightSnapshotAlarm)
// -> ανεκτικό στο Doze, ΧΩΡΙΣ να απαιτεί το ειδικό permission SCHEDULE_EXACT_ALARM, με το
// κόστος μιας μικρής πιθανής καθυστέρησης (τυπικά λεπτά) στην ώρα πυροδότησης.
// ============================================================================
class FytraMidnightSnapshotReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "FytraDebug"
    }

    // ΝΕΟ: σύντομο, τοπικό WakeLock — ΜΟΝΟ για να μην ξανακοιμηθεί η CPU ενόσω περιμένουμε
    // απάντηση από τον αισθητήρα εδώ μέσα. Παίρνεται και αφήνεται ΠΑΝΤΑ μέσα στην ίδια
    // μέθοδο (takeHourlySample/takeSnapshotAndReschedule), ΔΕΝ μοιράζεται με τίποτα άλλο,
    // ΔΕΝ αγγίζει τη ζωντανή καταγραφή/God Mode. Έχει ΚΑΙ δικό του αυτόματο timeout (10s)
    // σαν δίχτυ ασφαλείας, ώστε να ΜΗΝ μπορεί ποτέ να μείνει "κολλημένο".
    private fun acquireShortWakeLock(context: Context, tag: String): android.os.PowerManager.WakeLock? {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            val wl = pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "FytraDebug:$tag")
            wl?.setReferenceCounted(false)
            wl?.acquire(10000L)
            // ΝΕΟ (διαγνωστικό): καταγράφουμε ρητά αν το WakeLock αποκτήθηκε πράγματι, ώστε να
            // επιβεβαιώνεται στα logs — όχι μόνο να υποθέτουμε ότι δούλεψε.
            Log.d(TAG, "acquireShortWakeLock($tag): isHeld=" + (wl?.isHeld ?: false))
            wl
        } catch (e: Exception) {
            Log.d(TAG, "acquireShortWakeLock($tag) ΕΣΚΑΣΕ: " + e.message)
            null
        }
    }

    private fun releaseWakeLockSafely(wl: android.os.PowerManager.WakeLock?) {
        try {
            if (wl != null && wl.isHeld) {
                wl.release()
                Log.d(TAG, "releaseWakeLockSafely: αφέθηκε κανονικά")
            }
        } catch (e: Exception) {}
    }

    override fun onReceive(context: Context, intent: Intent?) {
        try {
            val action = intent?.action
            Log.d(TAG, "FytraMidnightSnapshotReceiver.onReceive: action=$action")
            if (action == Intent.ACTION_BOOT_COMPLETED) {
                // Τα alarms του AlarmManager ΔΕΝ επιζούν επανεκκίνηση συσκευής -> ξαναπρογραμματίζουμε.
                FytraStepCounterPlugin.scheduleMidnightSnapshotAlarm(context)
                FytraStepCounterPlugin.scheduleHourlySampleAlarm(context)
                FytraStepCounterPlugin.scheduleMidnightWidgetRolloverAlarm(context)
                // ΝΕΟ (17/12, ζητήθηκε ρητά): παίρνουμε ΚΑΙ ένα πρώτο στιγμιότυπο ΑΜΕΣΩΣ εδώ, στο ίδιο
                // το boot — καλεί την ΗΔΗ υπάρχουσα, ήδη δοκιμασμένη takeHourlySample() από κάτω (ΙΔΙΑ
                // ακριβώς συνάρτηση/διαδρομή με το κανονικό ωριαίο alarm, καμία νέα λογική/παραλλαγή).
                // ΣΚΟΠΟΣ: να μην μένει κανένα κενό ΧΩΡΙΣ σημείο αναφοράς μέχρι να πυροδοτηθεί το πρώτο
                // προγραμματισμένο ωριαίο alarm μετά το reboot. ΔΕΝ αγγίζει, ΔΕΝ εισάγει και ΔΕΝ καλεί
                // ΤΙΠΟΤΑ από το FytraStepForegroundService.kt ή το ζωντανό God Mode/v1/v2 filter μέσα
                // στο FytraStepCounterPlugin.kt — ίδιος, απομονωμένος side-channel (Σενάριο Γ) όπως πριν.
                takeHourlySample(context)
                return
            }
            if (action == FytraStepCounterPlugin.ACTION_HOURLY_SAMPLE) {
                takeHourlySample(context)
                return
            }
            if (action == FytraStepCounterPlugin.ACTION_MIDNIGHT_SNAPSHOT) {
                try {
                    val c = java.util.Calendar.getInstance()
                    val minsAfterMidnight = c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE) - 1
                    val msg = "alarm ΕΤΡΕΞΕ, καθυστέρηση ~" + minsAfterMidnight + " λεπτά μετά τις 00:01"
                    Log.d(TAG, "MIDNIGHT_DIAG: " + msg)
                    FytraStepCounterPlugin.appendSnapshotDiag(context, msg)
                } catch (e: Exception) {}
                takeSnapshotAndReschedule(context)
                return
            }
            if (action == FytraStepCounterPlugin.ACTION_MIDNIGHT_WIDGET_ROLLOVER) {
                // ΝΕΟ: πρώτη απόπειρα (attempt=0) της ξεχωριστής αλυσίδας widget-reset. Ξαναπρογραμματίζει
                // ΠΡΩΤΑ το επόμενο μεσάνυχτο (idempotent, ίδιο μοτίβο με takeSnapshotAndReschedule), ώστε
                // μια τυχόν αποτυχία ΑΠΟΨΕ να ΜΗΝ "σταματήσει" οριστικά τον μηχανισμό τις επόμενες μέρες.
                FytraStepCounterPlugin.scheduleMidnightWidgetRolloverAlarm(context)
                Log.d(TAG, "MIDNIGHT_DIAG: WIDGET_ROLLOVER απόπειρα #0 ξεκινάει")
                attemptMidnightWidgetRollover(context, 0)
                return
            }
            if (action == FytraStepCounterPlugin.ACTION_MIDNIGHT_WIDGET_RETRY) {
                val attempt = intent?.getIntExtra(FytraStepCounterPlugin.EXTRA_MIDNIGHT_WIDGET_RETRY_ATTEMPT, 1) ?: 1
                Log.d(TAG, "MIDNIGHT_DIAG: WIDGET_ROLLOVER απόπειρα #$attempt ξεκινάει")
                attemptMidnightWidgetRollover(context, attempt)
                return
            }
        } catch (e: Exception) {
            Log.d(TAG, "FytraMidnightSnapshotReceiver.onReceive ΕΣΚΑΣΕ: " + e.message)
        }
    }

    // ΝΕΟ: ωριαίο δείγμα του hardware μετρητή (βλ. FytraStepCounterPlugin.appendHourlySample). Μόνο ανάγνωση +
    // αποθήκευση, ξαναπρογραμματίζει πρώτα το επόμενο alarm ώστε η αλυσίδα να μη σπάει ποτέ.
    private fun takeHourlySample(context: Context) {
        FytraStepCounterPlugin.scheduleHourlySampleAlarm(context)
        // ΔΙΟΡΘΩΣΗ ΚΡΙΣΙΜΟΥ BUG (12/12 — βλ. πλήρες σχόλιο στο readFreshCachedRawCounter στο
        // FytraStepCounterPlugin.kt): δοκιμάζουμε ΠΡΩΤΑ την ήδη γνωστή, έγκυρη τιμή από τον μόνιμο
        // listener -- εξίσου ακριβής με φρέσκια ανάγνωση αισθητήρα, αλλά ΧΩΡΙΣ κανένα ρίσκο timeout.
        // Μόνο αν δεν υπάρχει (π.χ. πρώτη εκκίνηση ever, ή μόλις μετά από reboot) πέφτουμε στο ΠΑΛΙΟ,
        // ανέπαφο μονοπάτι listener+timeout παρακάτω.
        val cachedNow = FytraStepCounterPlugin.readFreshCachedRawCounter(context)
        if (cachedNow != null) {
            FytraStepCounterPlugin.appendHourlySample(context, System.currentTimeMillis(), cachedNow.first)
            Log.d(TAG, "takeHourlySample: χρησιμοποιήθηκε ήδη γνωστή τιμή (χωρίς αναμονή αισθητήρα) raw=" + cachedNow.first)
            return
        }
        val pendingResult = goAsync()
        val wakeLock = acquireShortWakeLock(context, "HourlySample")
        try {
            val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            val sensor = sm?.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
            if (sm == null || sensor == null) { releaseWakeLockSafely(wakeLock); pendingResult.finish(); return }
            val resolved = AtomicBoolean(false)
            val handler = Handler(Looper.getMainLooper())
            val retryRunnables = mutableListOf<Runnable>()
            lateinit var l: SensorEventListener
            val timeout = Runnable {
                if (resolved.compareAndSet(false, true)) {
                    try { sm.unregisterListener(l) } catch (e: Exception) {}
                    retryRunnables.forEach { handler.removeCallbacks(it) }
                    Log.d(TAG, "takeHourlySample: TIMEOUT -> χωρίς δείγμα (μετά από επαναλαμβανόμενα flush)")
                    releaseWakeLockSafely(wakeLock)
                    pendingResult.finish()
                }
            }
            l = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    if (!resolved.compareAndSet(false, true)) return
                    handler.removeCallbacks(timeout)
                    retryRunnables.forEach { handler.removeCallbacks(it) }
                    try {
                        sm.unregisterListener(this)
                        val raw = if (event.values.isNotEmpty()) event.values[0] else 0f
                        FytraStepCounterPlugin.appendHourlySample(context, System.currentTimeMillis(), raw)
                        Log.d(TAG, "takeHourlySample: αποθηκεύτηκε δείγμα raw=$raw")
                    } catch (e: Exception) {
                    } finally {
                        releaseWakeLockSafely(wakeLock)
                        pendingResult.finish()
                    }
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }
            // ΝΕΟ: εγγραφή ΜΕ batching (maxReportLatencyUs=Int.MAX_VALUE) + άμεσο flush() αμέσως μετά.
            // Σκοπός: σε συσκευές όπου ο αισθητήρας δεν στέλνει αμέσως την τρέχουσα τιμή σε νέο
            // listener παρά μόνο όταν γίνει ΠΡΑΓΜΑΤΙΚΟ νέο βήμα, το flush() αναγκάζει το Android να
            // αδειάσει ΟΠΟΙΑΔΗΠΟΤΕ ήδη υπάρχουσα τιμή από το buffer του αισθητήρα, χωρίς να απαιτείται
            // νέο βήμα. ΔΕΝ δημιουργεί ψεύτικο βήμα — απλά ζητάει να μας δοθεί η ΗΔΗ υπάρχουσα τιμή
            // πιο άμεσα. Αν η συσκευή δεν έχει τίποτα σε αναμονή, το flush() απλά δεν κάνει τίποτα και
            // συνεχίζουμε να περιμένουμε κανονικά μέχρι το timeout, όπως πριν.
            sm.registerListener(l, sensor, SensorManager.SENSOR_DELAY_FASTEST, Int.MAX_VALUE)
            try { sm.flush(l) } catch (e: Exception) {}
            // ΝΕΟ: επιπλέον επαναλαμβανόμενα flush() κάθε ~2s μέσα στο ίδιο παράθυρο αναμονής —
            // περισσότερες "ευκαιρίες" να απαντήσει ο αισθητήρας, αντί για μία μοναδική προσπάθεια.
            for (delayMs in longArrayOf(2000L, 4000L, 6000L)) {
                val retry = Runnable {
                    if (!resolved.get()) {
                        try { sm.flush(l) } catch (e: Exception) {}
                    }
                }
                retryRunnables.add(retry)
                handler.postDelayed(retry, delayMs)
            }
            handler.postDelayed(timeout, 8000L)
        } catch (e: Exception) {
            releaseWakeLockSafely(wakeLock)
            try { pendingResult.finish() } catch (e2: Exception) {}
        }
    }

    // ΝΕΟ (ζητήθηκε ρητά, 10/11): καλεί ΑΠΕΥΘΕΙΑΣ το ΗΔΗ υπάρχον, αυτο-διορθωτικό
    // FytraStepsWidgetProvider.hardwareCatchUpCore() -- ΚΑΜΙΑ νέα λογική reset/μέτρησης εδώ, μόνο
    // μια πιο πρώιμη/επαναλαμβανόμενη ευκαιρία να εκτελεστεί γύρω στα μεσάνυχτα, αντί να περιμένουμε
    // το κανονικό 30λεπτο refresh. Ελέγχει ΠΡΙΝ αν χρειάζεται καν (μπορεί η μέρα να έχει ήδη
    // διορθωθεί από αλλού -- π.χ. tap του χρήστη ή κανονικό refresh που πρόλαβε) και ΜΕΤΑ αν πέτυχε,
    // πριν αποφασίσει αν θα προγραμματίσει την επόμενη απόπειρα (έως 10 συνολικά, κάθε 2 λεπτά).
    private fun attemptMidnightWidgetRollover(context: Context, attempt: Int) {
        try {
            val todayKey = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Calendar.getInstance().time)
            val closedAppPrefs = context.getSharedPreferences(FytraStepCounterPlugin.CLOSED_APP_PREFS_NAME, Context.MODE_PRIVATE)
            val baselineDayKeyBefore = closedAppPrefs.getString(FytraStepCounterPlugin.KEY_DAILY_BASELINE_DAYKEY, "") ?: ""
            // ΔΙΟΡΘΩΣΗ (22/11, βλ. πλήρες σχόλιο στο hardwareCatchUpCore/oneShotListener στο
            // FytraStepsWidgetProvider.kt): το closedAppPrefs dayKey πλέον ΔΕΝ αλλάζει ποτέ ΜΟΝΟ από αυτό το
            // widget catch-up (ανήκει αποκλειστικά στο checkClosedAppSteps()/index.html) -- "ήδη OK" σημαίνει
            // ΤΩΡΑ είτε ότι η ίδια η εφαρμογή άνοιξε και το τακτοποίησε η ίδια (closedAppPrefs dayKey), είτε
            // ότι το widget έδειξε ήδη σωστά 0 για σήμερα από προηγούμενη απόπειρα/tap (widget dayKey).
            val widgetDayKeyBefore = context.getSharedPreferences(FytraStepsWidgetProvider.WIDGET_PREFS_NAME, Context.MODE_PRIVATE)
                .getString(FytraStepsWidgetProvider.KEY_WIDGET_DAYKEY, "") ?: ""
            if (baselineDayKeyBefore == todayKey || widgetDayKeyBefore == todayKey) {
                Log.d(TAG, "attemptMidnightWidgetRollover(#$attempt): ήδη σημερινή μέρα ($todayKey) -> καμία ενέργεια, διορθώθηκε ήδη από αλλού")
                FytraStepCounterPlugin.appendSnapshotDiag(context, "WIDGET_ROLLOVER #$attempt: ήδη OK, καμία ενέργεια")
                return
            }
            // ΔΙΟΡΘΩΣΗ (ζητήθηκε ρητά, 12/11 — επιβεβαιωμένο από πραγματικά logs: 7/7 αποτυχίες, πάντα
            // με "ΧΤΥΠΗΣΕ ΤΟ TIMEOUT (8000ms)"): το ΠΑΛΙΟ μονοπάτι goAsync()+8000L ΔΕΝ προλαβαίνει ΠΟΤΕ
            // τον αισθητήρα όσο η συσκευή κοιμάται. ΤΩΡΑ ξεκινάει το ΝΕΟ, ξεχωριστό
            // FytraMidnightWidgetCatchUpService (ΙΔΙΑ συνταγή με το ήδη δοκιμασμένο
            // FytraWidgetCatchUpService του tap-to-refresh, 6/11) που τρέχει ΕΚΤΟΣ goAsync() και έχει
            // 15000ms αντί για 8000ms. Η ΙΔΙΑ ακριβώς λογική απόφασης (πέτυχε/επόμενη απόπειρα/
            // εξαντλήθηκαν) μεταφέρθηκε ΜΕΣΑ στο service — βλ. FytraMidnightWidgetCatchUpService.kt.
            // ΑΣΦΑΛΕΙΑ (καμία υποβάθμιση αξιοπιστίας): αν η εκκίνηση του service πετάξει εξαίρεση για
            // οποιονδήποτε λόγο (π.χ. περιορισμό OEM), γίνεται ΑΜΕΣΗ υποχώρηση στο ΠΑΛΙΟ, ήδη γνωστό
            // goAsync()+8000L μονοπάτι — άρα η νυχτερινή απόπειρα ΔΕΝ μένει ποτέ χωρίς καμία ενέργεια.
            try {
                val svcIntent = Intent(context, FytraMidnightWidgetCatchUpService::class.java)
                svcIntent.putExtra("attempt", attempt)
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    context.startForegroundService(svcIntent)
                } else {
                    context.startService(svcIntent)
                }
                Log.d(TAG, "attemptMidnightWidgetRollover(#$attempt): startForegroundService/startService ΟΚ (δεν έσκασε)")
            } catch (e: Exception) {
                Log.d(TAG, "attemptMidnightWidgetRollover(#$attempt): startForegroundService/startService ΕΣΚΑΣΕ: " + e.javaClass.simpleName + ": " + e.message + " -> fallback στο παλιό goAsync()+8000L μονοπάτι")
                val pendingResult = goAsync()
                val wakeLock = acquireShortWakeLock(context, "MidnightWidgetRollover")
                FytraStepsWidgetProvider.hardwareCatchUpCore(context, 8000L) {
                    try {
                        // ΔΙΟΡΘΩΣΗ (22/11): ελέγχουμε ΤΩΡΑ το KEY_WIDGET_DAYKEY (η πραγματική, μετρήσιμη
                        // συνέπεια αυτής της κλήσης) -- ΟΧΙ πια το closedAppPrefs dayKey, που αυτή η κλήση
                        // ΔΕΝ το αγγίζει πλέον σκόπιμα (βλ. σχόλιο στο hardwareCatchUpCore).
                        val widgetDayKeyAfter = context.getSharedPreferences(FytraStepsWidgetProvider.WIDGET_PREFS_NAME, Context.MODE_PRIVATE)
                            .getString(FytraStepsWidgetProvider.KEY_WIDGET_DAYKEY, "") ?: ""
                        if (widgetDayKeyAfter == todayKey) {
                            Log.d(TAG, "attemptMidnightWidgetRollover(#$attempt): ΠΕΤΥΧΕ (fallback) -> widget μηδενίστηκε για $todayKey")
                            FytraStepCounterPlugin.appendSnapshotDiag(context, "WIDGET_ROLLOVER #$attempt: ΠΕΤΥΧΕ (fallback), widget μηδενίστηκε")
                        } else if (attempt < FytraStepCounterPlugin.MIDNIGHT_WIDGET_RETRY_MAX_ATTEMPTS) {
                            Log.d(TAG, "attemptMidnightWidgetRollover(#$attempt): ΑΠΕΤΥΧΕ (fallback, sensor timeout) -> προγραμματίζεται απόπειρα #" + (attempt + 1))
                            FytraStepCounterPlugin.scheduleMidnightWidgetRetryAlarm(context, attempt + 1)
                        } else {
                            Log.d(TAG, "attemptMidnightWidgetRollover(#$attempt): εξαντλήθηκαν οι απόπειρες (fallback) -> αναμονή κανονικού 30λεπτου refresh widget")
                            FytraStepCounterPlugin.appendSnapshotDiag(context, "WIDGET_ROLLOVER: εξαντλήθηκαν $attempt απόπειρες (fallback), αναμονή κανονικού refresh")
                        }
                    } catch (e2: Exception) {
                        Log.d(TAG, "attemptMidnightWidgetRollover onDone (fallback) ΕΣΚΑΣΕ: " + e2.message)
                    } finally {
                        releaseWakeLockSafely(wakeLock)
                        try { pendingResult.finish() } catch (e3: Exception) {}
                    }
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "attemptMidnightWidgetRollover ΕΣΚΑΣΕ: " + e.message)
        }
    }

    private fun takeSnapshotAndReschedule(context: Context) {
        // ΠΑΝΤΑ ξαναπρογραμματίζουμε ΠΡΩΤΑ το επόμενο alarm, ό,τι κι αν συμβεί με τον αισθητήρα
        // παρακάτω — ώστε ένα μεμονωμένο αποτυχημένο στιγμιότυπο να ΜΗΝ "σταματήσει" οριστικά τον
        // μηχανισμό για όλες τις επόμενες μέρες.
        FytraStepCounterPlugin.scheduleMidnightSnapshotAlarm(context)

        // "Χθες" σε σχέση με ΤΩΡΑ (τη στιγμή που πυροδοτήθηκε το alarm, λίγο μετά τα μεσάνυχτα) —
        // δηλαδή η ημέρα που μόλις έληξε.
        val yesterdayKey = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(
            Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }.time
        )
        // ΔΙΟΡΘΩΣΗ ΚΡΙΣΙΜΟΥ BUG (12/12 — βλ. πλήρες σχόλιο στο readFreshCachedRawCounter στο
        // FytraStepCounterPlugin.kt): ίδιο τέχνασμα με το takeHourlySample παραπάνω -- δοκιμάζουμε
        // ΠΡΩΤΑ την ήδη γνωστή, έγκυρη τιμή πριν περιμένουμε ένα γνήσιο νέο sensor event. Αυτό ήταν
        // η ΚΥΡΙΑ αιτία που το μεσονύκτιο στιγμιότυπο ΔΕΝ αποθηκευόταν σχεδόν ΠΟΤΕ σε αυτή τη συσκευή
        // (TIMEOUT -- κανείς δεν περπατούσε ΑΚΡΙΒΩΣ τα μεσάνυχτα), αφήνοντας το JS χωρίς αξιόπιστο
        // σημείο αναφοράς για να μοιράσει σωστά τα βήματα στις σωστές μέρες.
        val cachedNow = FytraStepCounterPlugin.readFreshCachedRawCounter(context)
        if (cachedNow != null) {
            val prefs = context.getSharedPreferences(FytraStepCounterPlugin.DAILY_SNAPSHOT_PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putFloat(FytraStepCounterPlugin.DAILY_SNAPSHOT_KEY_PREFIX + yesterdayKey, cachedNow.first).apply()
            Log.d(TAG, "takeSnapshotAndReschedule: αποθηκεύτηκε στιγμιότυπο $yesterdayKey = " + cachedNow.first + " (ήδη γνωστή τιμή, χωρίς αναμονή αισθητήρα)")
            FytraStepCounterPlugin.appendSnapshotDiag(context, "στιγμιότυπο $yesterdayKey = " + cachedNow.first + " ΑΠΟΘΗΚΕΥΤΗΚΕ (cached, χωρίς αναμονή)")
            FytraStepCounterPlugin.appendHourlySample(context, System.currentTimeMillis(), cachedNow.first)
            return
        }

        val pendingResult = goAsync()
        val wakeLock = acquireShortWakeLock(context, "MidnightSnapshot")
        try {
            val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            val counterSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
            if (sensorManager == null || counterSensor == null) {
                Log.d(TAG, "takeSnapshotAndReschedule: δεν υπάρχει TYPE_STEP_COUNTER -> skip")
                releaseWakeLockSafely(wakeLock)
                pendingResult.finish()
                return
            }
            val resolved = AtomicBoolean(false)
            val timeoutHandler = Handler(Looper.getMainLooper())
            val retryRunnables = mutableListOf<Runnable>()
            lateinit var oneShotListener: SensorEventListener
            val timeoutRunnable = Runnable {
                if (resolved.compareAndSet(false, true)) {
                    try { sensorManager.unregisterListener(oneShotListener) } catch (e: Exception) {}
                    retryRunnables.forEach { timeoutHandler.removeCallbacks(it) }
                    Log.d(TAG, "takeSnapshotAndReschedule: TIMEOUT -> δεν αποθηκεύτηκε στιγμιότυπο για $yesterdayKey (μετά από επαναλαμβανόμενα flush)")
                    FytraStepCounterPlugin.appendSnapshotDiag(context, "TIMEOUT: ο αισθητήρας δεν απάντησε, ΔΕΝ αποθηκεύτηκε στιγμιότυπο $yesterdayKey")
                    releaseWakeLockSafely(wakeLock)
                    pendingResult.finish()
                }
            }
            oneShotListener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    if (!resolved.compareAndSet(false, true)) return
                    timeoutHandler.removeCallbacks(timeoutRunnable)
                    retryRunnables.forEach { timeoutHandler.removeCallbacks(it) }
                    try {
                        sensorManager.unregisterListener(this)
                        val rawValue = if (event.values.isNotEmpty()) event.values[0] else 0f
                        val prefs = context.getSharedPreferences(FytraStepCounterPlugin.DAILY_SNAPSHOT_PREFS_NAME, Context.MODE_PRIVATE)
                        prefs.edit().putFloat(FytraStepCounterPlugin.DAILY_SNAPSHOT_KEY_PREFIX + yesterdayKey, rawValue).apply()
                        Log.d(TAG, "takeSnapshotAndReschedule: αποθηκεύτηκε στιγμιότυπο $yesterdayKey = $rawValue")
                        FytraStepCounterPlugin.appendSnapshotDiag(context, "στιγμιότυπο $yesterdayKey = $rawValue ΑΠΟΘΗΚΕΥΤΗΚΕ")
                        FytraStepCounterPlugin.appendHourlySample(context, System.currentTimeMillis(), rawValue)
                    } catch (e: Exception) {
                        Log.d(TAG, "takeSnapshotAndReschedule (listener) ΕΣΚΑΣΕ: " + e.message)
                    } finally {
                        releaseWakeLockSafely(wakeLock)
                        pendingResult.finish()
                    }
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }
            // ΝΕΟ: ίδιο batching+flush() τέχνασμα με το takeHourlySample (βλ. σχόλιο εκεί) — δεν αγγίζει
            // καμία λογική μέτρησης, μόνο προσπαθεί να «τραβήξει» πιο άμεσα την ΗΔΗ υπάρχουσα τιμή.
            sensorManager.registerListener(oneShotListener, counterSensor, SensorManager.SENSOR_DELAY_FASTEST, Int.MAX_VALUE)
            try { sensorManager.flush(oneShotListener) } catch (e: Exception) {}
            // ΝΕΟ: επιπλέον επαναλαμβανόμενα flush() κάθε ~2s μέσα στο ίδιο παράθυρο αναμονής —
            // περισσότερες "ευκαιρίες" να απαντήσει ο αισθητήρας, αντί για μία μοναδική προσπάθεια.
            for (delayMs in longArrayOf(2000L, 4000L, 6000L)) {
                val retry = Runnable {
                    if (!resolved.get()) {
                        try { sensorManager.flush(oneShotListener) } catch (e: Exception) {}
                    }
                }
                retryRunnables.add(retry)
                timeoutHandler.postDelayed(retry, delayMs)
            }
            timeoutHandler.postDelayed(timeoutRunnable, 8000L)
        } catch (e: Exception) {
            Log.d(TAG, "takeSnapshotAndReschedule ΕΣΚΑΣΕ: " + e.message)
            releaseWakeLockSafely(wakeLock)
            try { pendingResult.finish() } catch (e2: Exception) {}
        }
    }
}
