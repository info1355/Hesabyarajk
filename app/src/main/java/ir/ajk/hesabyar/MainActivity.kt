package ir.ajk.hesabyar

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Bundle
import android.view.View
import android.speech.RecognizerIntent
import android.widget.*
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.text.NumberFormat
import java.util.Locale

private class LedgerDb(a: Activity) : SQLiteOpenHelper(a, "hesabyar.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE accounts(id INTEGER PRIMARY KEY AUTOINCREMENT,name TEXT NOT NULL, balance INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE people(id INTEGER PRIMARY KEY AUTOINCREMENT,name TEXT NOT NULL, phone TEXT DEFAULT '')")
        db.execSQL("CREATE TABLE entries(id INTEGER PRIMARY KEY AUTOINCREMENT,kind TEXT NOT NULL,amount INTEGER NOT NULL,source TEXT DEFAULT '',destination TEXT DEFAULT '',person TEXT DEFAULT '',note TEXT DEFAULT '',created_at INTEGER NOT NULL)")
        db.execSQL("INSERT INTO accounts(name,balance) VALUES('نقدی',0)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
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

class MainActivity : Activity() {
    private lateinit var db: LedgerDb
    private lateinit var kind: Spinner
    private lateinit var amount: EditText
    private lateinit var source: EditText
    private lateinit var destination: EditText
    private lateinit var person: EditText
    private lateinit var note: EditText
    private lateinit var command: EditText
    private lateinit var dashboard: TextView
    private lateinit var recent: TextView
    private val speechRequest=741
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
        root.addView(label("فرمان صوتی یا نوشتاری"))
        command=field("مثلاً: بیست هزار تومان از نورا برداشت کن و به عباس بده"); root.addView(command)
        root.addView(button("🎙 دریافت فرمان صوتی",::listen))
        root.addView(button("تجزیه فرمان و پر کردن کادرها",::parseCommand))
        root.addView(label("نوع عملیات"))
        kind=Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,listOf("درآمد","هزینه","انتقال","قرض پرداختی","قرض دریافتی")) }; root.addView(kind)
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
            ActivityCompat.requestPermissions(this,arrayOf(Manifest.permission.RECORD_AUDIO),speechRequest); return
        }
        val i=Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE,"fa-IR")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE,"fa-IR")
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE,true)
            putExtra(RecognizerIntent.EXTRA_PROMPT,"فرمان حسابداری را بیان کنید")
        }
        try { startActivityForResult(i,speechRequest) } catch(_:Exception) { Toast.makeText(this,"سرویس تشخیص گفتار فارسی روی گوشی در دسترس نیست؛ فرمان را تایپ کنید.",Toast.LENGTH_LONG).show() }
    }
    @Deprecated("Deprecated by Android but retained for API 23 compatibility")
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode==speechRequest && resultCode==RESULT_OK) {
            val spoken=data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty()
            if(spoken.isNotBlank()) { command.setText(spoken); parseCommand() }
        }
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
