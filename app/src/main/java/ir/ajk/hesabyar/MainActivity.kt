package ir.ajk.hesabyar

import android.Manifest
import android.app.Activity
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Bundle
import android.os.Environment
import android.speech.RecognizerIntent
import android.view.View
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import android.widget.*
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipInputStream
import java.text.NumberFormat
import java.util.Locale

private class LedgerDb(a: Activity) : SQLiteOpenHelper(a, "hesabyar.db", null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE accounts(id INTEGER PRIMARY KEY AUTOINCREMENT,name TEXT NOT NULL, balance INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE people(id INTEGER PRIMARY KEY AUTOINCREMENT,name TEXT NOT NULL, phone TEXT DEFAULT "", balance INTEGER NOT NULL DEFAULT 0)
        db.execSQL("CREATE TABLE entries(id INTEGER PRIMARY KEY AUTOINCREMENT,kind TEXT NOT NULL,amount INTEGER NOT NULL,source TEXT DEFAULT '',destination TEXT DEFAULT '',person TEXT DEFAULT '',note TEXT DEFAULT '',created_at INTEGER NOT NULL)")
        db.execSQL("INSERT INTO accounts(name,balance) VALUES('نقدی',0)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if(oldVersion < 2) {
            try { db.execSQL("ALTER TABLE people ADD COLUMN balance INTEGER NOT NULL DEFAULT 0") } catch(_:Exception) {}
        }
    }
    fun hasAccount(name:String):Boolean {
        readableDatabase.rawQuery("SELECT 1 FROM accounts WHERE name=?", arrayOf(name)).use { return it.moveToFirst() }
    }
    fun accounts(): List<String> {
        val out= mutableListOf<String>(); readableDatabase.rawQuery("SELECT name FROM accounts ORDER BY id",null).use { c -> while(c.moveToNext()) out.add(c.getString(0)) }; return out
    }
    fun balance(): Long { readableDatabase.rawQuery("SELECT COALESCE(SUM(balance),0) FROM accounts",null).use { c -> if(c.moveToFirst()) return c.getLong(0) }; return 0 }
    fun addEntry(kind:String, amount:Long, source:String, destination:String, person:String, note:String) {
        val db=writableDatabase
        db.beginTransaction()
        try {
            val v=ContentValues().apply { put("kind",kind); put("amount",amount); put("source",source); put("destination",destination); put("person",person); put("note",note); put("created_at",System.currentTimeMillis()) }
            db.insertOrThrow("entries",null,v)
            fun change(name:String, delta:Long) {
                if(name.isBlank()) return
                db.execSQL("INSERT OR IGNORE INTO accounts(name,balance) VALUES(?,0)", arrayOf(name))
                db.execSQL("UPDATE accounts SET balance=balance+? WHERE name=?", arrayOf(delta,name))
            }
            when(kind) {
                "درآمد" -> change(destination.ifBlank { source }, amount)
                "هزینه" -> change(source, -amount)
                "انتقال" -> { change(source,-amount); change(destination,amount) }
                "قرض پرداختی" -> change(source,-amount)
                "قرض دریافتی" -> change(destination.ifBlank { source },amount)
                "افتتاح حساب" -> change(destination,amount)
                "خرید نسیه" -> {
                    if(person.isNotBlank()) db.execSQL("INSERT INTO people(name,balance) VALUES(?,?) ON CONFLICT(name) DO UPDATE SET balance=balance+excluded.balance", arrayOf(person,amount))
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    fun recent(): List<String> {
        val out= mutableListOf<String>()
        readableDatabase.rawQuery("SELECT kind,amount,person,note FROM entries ORDER BY id DESC LIMIT 8",null).use { c ->
            while(c.moveToNext()) out.add("${c.getString(0)} | ${NumberFormat.getNumberInstance(Locale("fa","IR")).format(c.getLong(1))} تومان | ${c.getString(2)} ${c.getString(3)}")
        }
        return out
    }
}

class MainActivity : Activity(), RecognitionListener {
    private lateinit var db: LedgerDb
    private lateinit var kind: Spinner
    private lateinit var amount: EditText
    private lateinit var source: EditText
    private lateinit var destination: EditText
    private lateinit var person: EditText
    private lateinit var note: EditText
    private lateinit var command: EditText
    private lateinit var speechMode: Spinner
    private lateinit var dashboard: TextView
    private lateinit var recent: TextView
    private val speechRequest=741
    private val onlineSpeechRequest=742
    private var offlineDownloadId:Long=-1L
    private val modelUrl="https://alphacephei.com/vosk/models/vosk-model-small-fa-0.42.zip"
    private var offlineModel: Model? = null
    private var speechService: SpeechService? = null
    private var modelLoading = false
    private fun field(hint:String): EditText = EditText(this).apply { this.hint=hint; textSize=16f; setSingleLine(true) }
    private fun label(s:String)=TextView(this).apply { text=s; textSize=15f; setPadding(0,12,0,2) }
    private fun button(s:String, action:()->Unit)=Button(this).apply { text=s; setOnClickListener { action() } }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        db=LedgerDb(this)
        val root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(20,18,20,24); layoutDirection=View.LAYOUT_DIRECTION_RTL }
        val scroll=ScrollView(this); scroll.addView(root)
        root.addView(TextView(this).apply { text="حساب‌یار AJK"; textSize=27f; setTextColor(0xFF006B45.toInt()); setPadding(0,4,0,8) })
        dashboard=label(""); root.addView(dashboard)
        root.addView(label("حالت دستیار صوتی"))
        speechMode=Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,listOf("آنلاین","آفلاین")) }; root.addView(speechMode)
        root.addView(button("دریافت / آماده‌سازی بسته صوتی آفلاین (حدود ۵۳ مگابایت)",::downloadOrPrepareModel))
        root.addView(label("حالت آنلاین به سرویس گفتار گوشی و اینترنت وابسته است؛ حالت آفلاین پس از دریافت یک‌باره بسته، بدون اینترنت کار می‌کند."))
        root.addView(label("فرمان صوتی یا تایپ مستقیم فرمان"))
        command=field("فرمان را اینجا تایپ کنید؛ مثال: پنج میلیون تومان به حساب مهر واریز کن"); root.addView(command)
        root.addView(button("🎙 دریافت فرمان صوتی",::listen))
        root.addView(button("تجزیه فرمان تایپی / صوتی و پر کردن کادرها",::parseCommand))
        root.addView(label("نوع عملیات"))
        kind=Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,listOf("درآمد","هزینه","انتقال","قرض پرداختی","قرض دریافتی","افتتاح حساب","خرید نسیه")) }; root.addView(kind)
        amount=field("مبلغ به تومان"); root.addView(label("مبلغ (تومان)")); root.addView(amount)
        source=field("حساب مبدأ"); root.addView(label("حساب مبدأ")); root.addView(source)
        destination=field("حساب مقصد"); root.addView(label("حساب مقصد")); root.addView(destination)
        person=field("نام شخص / فروشگاه"); root.addView(label("طرف حساب")); root.addView(person)
        note=field("توضیحات"); root.addView(label("توضیحات")); root.addView(note)
        root.addView(button("تأیید و ثبت تراکنش",::saveEntry))
        root.addView(label("آخرین تراکنش‌ها"))
        recent=label(""); root.addView(recent)
        root.addView(label("یادآوری: تشخیص صوت به سرویس گفتار نصب‌شده در گوشی وابسته است؛ حالت آفلاین فقط در صورت پشتیبانی همان سرویس کار می‌کند."))
        refresh()
        setContentView(scroll)
    }
    private fun listen() {
        if(ContextCompat.checkSelfPermission(this,Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,arrayOf(Manifest.permission.RECORD_AUDIO),speechRequest)
            return
        }
        startSelectedSpeechMode()
    }
    private fun startSelectedSpeechMode() {
        if(speechMode.selectedItemPosition==0) startOnlineListening() else startOfflineListening()
    }
    private fun startOnlineListening() {
        if(!android.speech.SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this,"سرویس تشخیص گفتار آنلاین روی گوشی در دسترس نیست.",Toast.LENGTH_LONG).show()
            return
        }
        try {
            val intent=Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE,"fa-IR")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE,"fa-IR")
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE,false)
                putExtra(RecognizerIntent.EXTRA_PROMPT,"فرمان فارسی خود را بیان کنید")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS,3)
            }
            startActivityForResult(intent,onlineSpeechRequest)
        } catch(e:Exception) {
            Toast.makeText(this,"سرویس آنلاین گفتار قابل اجرا نیست: ${e.message}",Toast.LENGTH_LONG).show()
        }
    }
    private fun modelDirectory():File = File(filesDir,"vosk-model-small-fa-0.42")
    private fun downloadFile():File = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),"vosk-model-small-fa-0.42.zip")
    private fun downloadOrPrepareModel() {
        if(modelDirectory().isDirectory && File(modelDirectory(),"am").isDirectory) {
            Toast.makeText(this,"بسته آفلاین فارسی از قبل آماده است.",Toast.LENGTH_LONG).show()
            return
        }
        val prefs=getSharedPreferences("speech",MODE_PRIVATE)
        offlineDownloadId=prefs.getLong("download_id",-1L)
        if(offlineDownloadId!=-1L && checkDownloadStatus()) return
        try {
            val request=DownloadManager.Request(Uri.parse(modelUrl)).apply {
                setTitle("بسته گفتار فارسی حساب‌یار")
                setDescription("دریافت یک‌باره مدل آفلاین فارسی؛ حدود ۵۳ مگابایت")
                setMimeType("application/zip")
                setAllowedOverMetered(true)
                setAllowedOverRoaming(false)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalFilesDir(this@MainActivity,Environment.DIRECTORY_DOWNLOADS,"vosk-model-small-fa-0.42.zip")
            }
            val manager=getSystemService(DOWNLOAD_SERVICE) as DownloadManager
            offlineDownloadId=manager.enqueue(request)
            prefs.edit().putLong("download_id",offlineDownloadId).apply()
            Toast.makeText(this,"دانلود بسته آغاز شد. می‌توانید برنامه را ببندید؛ بعداً دوباره همین دکمه را بزنید.",Toast.LENGTH_LONG).show()
        } catch(e:Exception) {
            Toast.makeText(this,"شروع دانلود ممکن نشد: ${e.message}",Toast.LENGTH_LONG).show()
        }
    }
    private fun checkDownloadStatus():Boolean {
        if(offlineDownloadId==-1L) return false
        val manager=getSystemService(DOWNLOAD_SERVICE) as DownloadManager
        val query=DownloadManager.Query().setFilterById(offlineDownloadId)
        manager.query(query).use { cursor ->
            if(!cursor.moveToFirst()) return false
            val status=cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            when(status) {
                DownloadManager.STATUS_PENDING,DownloadManager.STATUS_RUNNING,DownloadManager.STATUS_PAUSED -> {
                    val sofar=cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                    val total=cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                    val pct=if(total>0) (sofar*100/total).toInt() else 0
                    Toast.makeText(this,"دانلود بسته صوتی در حال انجام است: $pct٪",Toast.LENGTH_LONG).show()
                    return true
                }
                DownloadManager.STATUS_SUCCESSFUL -> {
                    val file=downloadFile()
                    if(file.exists() && file.length()>0) extractOfflineModel(file)
                    else Toast.makeText(this,"فایل دانلودشده پیدا نشد؛ دوباره دانلود کنید.",Toast.LENGTH_LONG).show()
                    return true
                }
                DownloadManager.STATUS_FAILED -> {
                    val reason=cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                    Toast.makeText(this,"دانلود ناموفق بود (کد $reason). اتصال را بررسی و دوباره تلاش کنید.",Toast.LENGTH_LONG).show()
                    getSharedPreferences("speech",MODE_PRIVATE).edit().remove("download_id").apply()
                    offlineDownloadId=-1L
                    return false
                }
            }
        }
        return false
    }
    private fun extractOfflineModel(zipFile:File) {
        Toast.makeText(this,"دانلود کامل شد؛ در حال آماده‌سازی بسته صوتی…",Toast.LENGTH_LONG).show()
        Thread {
            try {
                val temp=File(filesDir,"model-extract-temp")
                temp.deleteRecursively()
                temp.mkdirs()
                ZipInputStream(FileInputStream(zipFile)).use { zis ->
                    var entry=zis.nextEntry
                    val base=temp.canonicalPath+File.separator
                    while(entry!=null) {
                        val out=File(temp,entry.name)
                        val canonical=out.canonicalPath
                        if(!canonical.startsWith(base)) throw SecurityException("Invalid archive path")
                        if(entry.isDirectory) out.mkdirs() else {
                            out.parentFile?.mkdirs()
                            FileOutputStream(out).use { fos ->
                                val buffer=ByteArray(8192)
                                while(true) { val n=zis.read(buffer); if(n<=0) break; fos.write(buffer,0,n) }
                            }
                        }
                        zis.closeEntry()
                        entry=zis.nextEntry
                    }
                }
                val candidate=File(temp,"vosk-model-small-fa-0.42")
                val found=if(File(candidate,"am").isDirectory && File(candidate,"conf").isDirectory) candidate
                    else temp.listFiles()?.firstOrNull { File(it,"am").isDirectory && File(it,"conf").isDirectory }
                if(found==null) throw IllegalStateException("ساختار مدل معتبر نیست")
                val target=modelDirectory()
                target.deleteRecursively()
                if(!found.renameTo(target)) {
                    found.copyRecursively(target,overwrite=true)
                }
                temp.deleteRecursively()
                zipFile.delete()
                runOnUiThread {
                    Toast.makeText(this,"بسته صوتی آفلاین آماده استفاده است.",Toast.LENGTH_LONG).show()
                    loadOfflineModel()
                }
            } catch(e:Exception) {
                runOnUiThread { Toast.makeText(this,"آماده‌سازی مدل ناموفق بود: ${e.message}",Toast.LENGTH_LONG).show() }
            }
        }.start()
    }
    private fun loadOfflineModel():Boolean {
        if(offlineModel!=null) return true
        val dir=modelDirectory()
        if(!File(dir,"am").isDirectory || !File(dir,"conf").isDirectory) return false
        return try {
            offlineModel=Model(dir.absolutePath)
            true
        } catch(e:Exception) {
            Toast.makeText(this,"بارگذاری مدل آفلاین ناموفق بود: ${e.message}",Toast.LENGTH_LONG).show()
            false
        }
    }
    private fun startOfflineListening() {
        if(speechService!=null) {
            speechService?.stop()
            speechService?.shutdown()
            speechService=null
            return
        }
        if(!loadOfflineModel()) {
            Toast.makeText(this,"ابتدا بسته صوتی آفلاین را با دکمه دریافت کنید؛ دریافت آن یک‌بار و حدود ۵۳ مگابایت است.",Toast.LENGTH_LONG).show()
            return
        }
        try {
            val recognizer=Recognizer(offlineModel!!,16000.0f)
            speechService=SpeechService(recognizer,16000.0f)
            speechService?.startListening(this)
            Toast.makeText(this,"حالت آفلاین آماده شنیدن فرمان فارسی است.",Toast.LENGTH_LONG).show()
        } catch(e:Exception) {
            speechService=null
            Toast.makeText(this,"خطا در راه‌اندازی تشخیص گفتار آفلاین: ${e.message}",Toast.LENGTH_LONG).show()
        }
    }
    private fun speechText(hypothesis:String):String {
        return try { JSONObject(hypothesis).optString("text","").trim() } catch(_:Exception) { hypothesis.trim() }
    }
    override fun onResult(hypothesis:String) { }
    override fun onFinalResult(hypothesis:String) { acceptSpeech(hypothesis) }
    override fun onPartialResult(hypothesis:String) { }
    private fun acceptSpeech(hypothesis:String) {
        val spoken=speechText(hypothesis)
        if(spoken.isNotBlank()) runOnUiThread {
            command.setText(spoken)
            parseCommand()
            speechService?.stop()
            speechService?.shutdown()
            speechService=null
        }
    }
    override fun onError(e:Exception) {
        runOnUiThread {
            speechService?.shutdown()
            speechService=null
            Toast.makeText(this,"خطای تشخیص گفتار آفلاین: ${e.message}",Toast.LENGTH_LONG).show()
        }
    }
    override fun onTimeout() {
        runOnUiThread {
            speechService?.stop()
            speechService?.shutdown()
            speechService=null
            Toast.makeText(this,"صدایی دریافت نشد؛ دوباره تلاش کنید.",Toast.LENGTH_SHORT).show()
        }
    }
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode==onlineSpeechRequest) {
            if(resultCode==Activity.RESULT_OK) {
                val spoken=data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty()
                if(spoken.isNotBlank()) {
                    command.setText(spoken)
                    parseCommand()
                } else Toast.makeText(this,"گفتاری دریافت نشد؛ دوباره تلاش کنید.",Toast.LENGTH_SHORT).show()
            } else Toast.makeText(this,"تشخیص آنلاین لغو شد یا سرویس پاسخ نداد.",Toast.LENGTH_SHORT).show()
        }
    }
    override fun onRequestPermissionsResult(requestCode:Int,permissions:Array<out String>,grantResults:IntArray) {
        super.onRequestPermissionsResult(requestCode,permissions,grantResults)
        if(requestCode==speechRequest) {
            if(grantResults.isNotEmpty() && grantResults[0]==PackageManager.PERMISSION_GRANTED) startSelectedSpeechMode()
            else Toast.makeText(this,"برای فرمان صوتی، اجازه استفاده از میکروفون لازم است.",Toast.LENGTH_LONG).show()
        }
    }
    override fun onDestroy() {
        speechService?.stop()
        speechService?.shutdown()
        offlineModel?.close()
        super.onDestroy()
    }
    private fun normalized(s:String):String {
        val map=mapOf('۰' to '0','۱' to '1','۲' to '2','۳' to '3','۴' to '4','۵' to '5','۶' to '6','۷' to '7','۸' to '8','۹' to '9','٠' to '0','١' to '1','٢' to '2','٣' to '3','٤' to '4','٥' to '5','٦' to '6','٧' to '7','٨' to '8','٩' to '9')
        return s.map { map[it] ?: it }.joinToString("").replace(",","").replace("٬","")
    }
    private fun parseCommand() {
        val raw=command.text.toString().trim()
        val t=normalized(raw)
        val number=Regex("\\d+").find(t)?.value?.toLongOrNull()
        if(number!=null) amount.setText(number.toString())
        val lower=raw
        val selected=when {
            listOf("انتقال","جابجا","واریز به حساب","از حساب.*به حساب").any { Regex(it).containsMatchIn(lower) } -> "انتقال"
            listOf("هزینه","خرید","پرداخت","برداشت").any { lower.contains(it) } -> "هزینه"
            listOf("قرض","وام دادم","قرض دادم").any { lower.contains(it) } -> "قرض پرداختی"
            listOf("قرض گرفتم","وام گرفتم").any { lower.contains(it) } -> "قرض دریافتی"
            listOf("درآمد","دریافت کردم","حقوق").any { lower.contains(it) } -> "درآمد"
            else -> null
        }
        if(selected!=null) kind.setSelection(listOf("درآمد","هزینه","انتقال","قرض پرداختی","قرض دریافتی").indexOf(selected))
        db.accounts().firstOrNull { lower.contains(it) }?.let { source.setText(it) }
        val names=Regex("(?:برای|به)\\s+([آ-یء-ي]+(?:\\s+[آ-یء-ي]+){0,2})").find(lower)?.groupValues?.get(1)
        if(names!=null) person.setText(names)
        if(lower.contains("برای") || lower.contains("به حساب")) destination.setText(names ?: "")
        note.setText(raw)
        Toast.makeText(this,"اطلاعات تا حد امکان استخراج شد؛ همه کادرها را بررسی و اصلاح کنید.",Toast.LENGTH_LONG).show()
    }
    private fun saveEntry() {
        val n=normalized(amount.text.toString()).toLongOrNull()
        if(n==null || n<=0) { amount.error="مبلغ معتبر به تومان وارد کنید"; return }
        val k=kind.selectedItem.toString()
        if((k=="هزینه" || k=="انتقال" || k=="قرض پرداختی") && source.text.isBlank()) { source.error="حساب مبدأ را مشخص کنید"; return }
        if(k=="انتقال" && destination.text.isBlank()) { destination.error="حساب مقصد را مشخص کنید"; return }
        db.addEntry(k,n,source.text.toString().trim(),destination.text.toString().trim(),person.text.toString().trim(),note.text.toString().trim())
        Toast.makeText(this,"تراکنش ثبت شد.",Toast.LENGTH_SHORT).show()
        command.text.clear(); amount.text.clear(); person.text.clear(); note.text.clear(); refresh()
    }
    private fun refresh() {
        val f=NumberFormat.getNumberInstance(Locale("fa","IR"))
        dashboard.text="مجموع موجودی حساب‌ها: ${f.format(db.balance())} تومان"
        recent.text=db.recent().joinToString("\\n").ifBlank { "هنوز تراکنشی ثبت نشده است." }
    }
}
