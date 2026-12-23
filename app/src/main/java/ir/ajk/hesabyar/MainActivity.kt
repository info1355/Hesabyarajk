package ir.ajk.hesabyar

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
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

private data class AccountRecord(val id:Long,val name:String,val bank:String,val accountNo:String,val cardNo:String,val balance:Long,val notes:String)
private data class PersonRecord(val id:Long,val name:String,val surname:String,val phone:String,val cardNo:String,val address:String,val balance:Long,val notes:String)
private data class BillRecord(val id:Long,val type:String,val provider:String,val billId:String,val paymentId:String,val amount:Long,val dueDate:String,val paid:Boolean,val notes:String)

private class LedgerDb(a: Activity) : SQLiteOpenHelper(a, "hesabyar.db", null, 3) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE accounts(id INTEGER PRIMARY KEY AUTOINCREMENT,name TEXT NOT NULL, balance INTEGER NOT NULL DEFAULT 0,bank_name TEXT NOT NULL DEFAULT '',account_number TEXT NOT NULL DEFAULT '',card_number TEXT NOT NULL DEFAULT '',notes TEXT NOT NULL DEFAULT '')")
        db.execSQL("CREATE TABLE people(id INTEGER PRIMARY KEY AUTOINCREMENT,name TEXT NOT NULL, phone TEXT DEFAULT '', balance INTEGER NOT NULL DEFAULT 0,surname TEXT NOT NULL DEFAULT '',card_number TEXT NOT NULL DEFAULT '',address TEXT NOT NULL DEFAULT '',notes TEXT NOT NULL DEFAULT '')")
        db.execSQL("CREATE TABLE entries(id INTEGER PRIMARY KEY AUTOINCREMENT,kind TEXT NOT NULL,amount INTEGER NOT NULL,source TEXT DEFAULT '',destination TEXT DEFAULT '',person TEXT DEFAULT '',note TEXT DEFAULT '',created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE bills(id INTEGER PRIMARY KEY AUTOINCREMENT,type TEXT NOT NULL,provider TEXT NOT NULL,bill_id TEXT DEFAULT '',payment_id TEXT DEFAULT '',amount INTEGER NOT NULL DEFAULT 0,due_date TEXT DEFAULT '',paid INTEGER NOT NULL DEFAULT 0,notes TEXT DEFAULT '')")
        db.execSQL("INSERT INTO accounts(name,balance) VALUES('نقدی',0)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if(oldVersion < 2) {
            try { db.execSQL("ALTER TABLE people ADD COLUMN balance INTEGER NOT NULL DEFAULT 0") } catch(_:Exception) {}
        }
        if(oldVersion < 3) {
            listOf(
                "ALTER TABLE accounts ADD COLUMN bank_name TEXT NOT NULL DEFAULT ''",
                "ALTER TABLE accounts ADD COLUMN account_number TEXT NOT NULL DEFAULT ''",
                "ALTER TABLE accounts ADD COLUMN card_number TEXT NOT NULL DEFAULT ''",
                "ALTER TABLE accounts ADD COLUMN notes TEXT NOT NULL DEFAULT ''",
                "ALTER TABLE people ADD COLUMN surname TEXT NOT NULL DEFAULT ''",
                "ALTER TABLE people ADD COLUMN card_number TEXT NOT NULL DEFAULT ''",
                "ALTER TABLE people ADD COLUMN address TEXT NOT NULL DEFAULT ''",
                "ALTER TABLE people ADD COLUMN notes TEXT NOT NULL DEFAULT ''",
                "CREATE TABLE IF NOT EXISTS bills(id INTEGER PRIMARY KEY AUTOINCREMENT,type TEXT NOT NULL,provider TEXT NOT NULL,bill_id TEXT DEFAULT '',payment_id TEXT DEFAULT '',amount INTEGER NOT NULL DEFAULT 0,due_date TEXT DEFAULT '',paid INTEGER NOT NULL DEFAULT 0,notes TEXT DEFAULT '')"
            ).forEach { try { db.execSQL(it) } catch(_:Exception) {} }
        }
    }
    fun hasAccount(name:String):Boolean {
        readableDatabase.rawQuery("SELECT 1 FROM accounts WHERE name=?", arrayOf(name)).use { return it.moveToFirst() }
    }
    fun accounts(): List<String> {
        val out= mutableListOf<String>(); readableDatabase.rawQuery("SELECT name FROM accounts ORDER BY id",null).use { c -> while(c.moveToNext()) out.add(c.getString(0)) }; return out
    }
    fun balance(): Long { readableDatabase.rawQuery("SELECT COALESCE(SUM(balance),0) FROM accounts",null).use { c -> if(c.moveToFirst()) return c.getLong(0) }; return 0 }
    fun accountRecords():List<AccountRecord> {
        val out=mutableListOf<AccountRecord>()
        readableDatabase.rawQuery("SELECT id,name,bank_name,account_number,card_number,balance,notes FROM accounts ORDER BY id",null).use { c ->
            while(c.moveToNext()) out.add(AccountRecord(c.getLong(0),c.getString(1),c.getString(2),c.getString(3),c.getString(4),c.getLong(5),c.getString(6)))
        }; return out
    }
    fun saveAccount(id:Long,name:String,bank:String,accountNo:String,cardNo:String,openingBalance:Long,notes:String) {
        require(name.isNotBlank()) { "نام حساب الزامی است." }
        val d=writableDatabase
        val duplicate=d.rawQuery("SELECT 1 FROM accounts WHERE name=? AND id<>?",arrayOf(name,id.toString())).use { it.moveToFirst() }
        require(!duplicate) { "نام این حساب قبلاً ثبت شده است." }
        if(id==0L) {
            val v=ContentValues().apply { put("name",name);put("bank_name",bank);put("account_number",accountNo);put("card_number",cardNo);put("balance",openingBalance);put("notes",notes) }
            d.insertOrThrow("accounts",null,v)
            if(openingBalance>0) {
                val e=ContentValues().apply { put("kind","افتتاح حساب");put("amount",openingBalance);put("source","");put("destination",name);put("person","");put("note","موجودی افتتاحیه");put("created_at",System.currentTimeMillis()) }
                d.insertOrThrow("entries",null,e)
            }
        } else {
            val old=d.rawQuery("SELECT name FROM accounts WHERE id=?",arrayOf(id.toString())).use { if(it.moveToFirst()) it.getString(0) else null }
                ?: throw IllegalStateException("حساب پیدا نشد.")
            d.execSQL("UPDATE accounts SET name=?,bank_name=?,account_number=?,card_number=?,notes=? WHERE id=?",arrayOf(name,bank,accountNo,cardNo,notes,id))
            if(old!=name) {
                d.execSQL("UPDATE entries SET source=? WHERE source=?",arrayOf(name,old))
                d.execSQL("UPDATE entries SET destination=? WHERE destination=?",arrayOf(name,old))
            }
        }
    }
    fun deleteAccount(id:Long) {
        val d=writableDatabase
        val row=d.rawQuery("SELECT name,balance FROM accounts WHERE id=?",arrayOf(id.toString())).use { if(it.moveToFirst()) it.getString(0) to it.getLong(1) else null }
            ?: throw IllegalStateException("حساب پیدا نشد.")
        require(row.second==0L) { "برای حذف، ابتدا موجودی حساب را به صفر برسانید." }
        val used=d.rawQuery("SELECT 1 FROM entries WHERE source=? OR destination=? LIMIT 1",arrayOf(row.first,row.first)).use { it.moveToFirst() }
        require(!used) { "این حساب سابقه تراکنش دارد؛ برای حفظ سوابق، حذف آن مجاز نیست." }
        d.delete("accounts","id=?",arrayOf(id.toString()))
    }
    fun personRecords():List<PersonRecord> {
        val out=mutableListOf<PersonRecord>()
        readableDatabase.rawQuery("SELECT id,name,surname,phone,card_number,address,balance,notes FROM people ORDER BY name,surname",null).use { c ->
            while(c.moveToNext()) out.add(PersonRecord(c.getLong(0),c.getString(1),c.getString(2),c.getString(3),c.getString(4),c.getString(5),c.getLong(6),c.getString(7)))
        }; return out
    }
    fun savePerson(id:Long,name:String,surname:String,phone:String,cardNo:String,address:String,notes:String) {
        require(name.isNotBlank()) { "نام شخص الزامی است." }
        val d=writableDatabase
        if(id==0L) {
            val v=ContentValues().apply { put("name",name);put("surname",surname);put("phone",phone);put("card_number",cardNo);put("address",address);put("notes",notes) }
            d.insertOrThrow("people",null,v)
        } else {
            val old=d.rawQuery("SELECT name,surname FROM people WHERE id=?",arrayOf(id.toString())).use { if(it.moveToFirst()) it.getString(0)+" "+it.getString(1) else null }
                ?: throw IllegalStateException("شخص پیدا نشد.")
            val full="$name $surname".trim()
            val v=ContentValues().apply { put("name",name);put("surname",surname);put("phone",phone);put("card_number",cardNo);put("address",address);put("notes",notes) }
            d.update("people",v,"id=?",arrayOf(id.toString()))
            if(old.trim()!=full) d.execSQL("UPDATE entries SET person=? WHERE person=?",arrayOf(full,old.trim()))
        }
    }
    fun deletePerson(id:Long) {
        val d=writableDatabase
        val row=d.rawQuery("SELECT name,surname,balance FROM people WHERE id=?",arrayOf(id.toString())).use { if(it.moveToFirst()) Triple(it.getString(0),it.getString(1),it.getLong(2)) else null }
            ?: throw IllegalStateException("شخص پیدا نشد.")
        require(row.third==0L) { "این شخص مانده بدهی یا طلب دارد؛ ابتدا آن را تسویه کنید." }
        val full=(row.first+" "+row.second).trim()
        val used=d.rawQuery("SELECT 1 FROM entries WHERE person=? LIMIT 1",arrayOf(full)).use { it.moveToFirst() }
        require(!used) { "این شخص سابقه تراکنش دارد؛ برای حفظ سوابق، حذف او مجاز نیست." }
        d.delete("people","id=?",arrayOf(id.toString()))
    }
    fun billRecords():List<BillRecord> {
        val out=mutableListOf<BillRecord>()
        readableDatabase.rawQuery("SELECT id,type,provider,bill_id,payment_id,amount,due_date,paid,notes FROM bills ORDER BY paid,due_date,id DESC",null).use { c ->
            while(c.moveToNext()) out.add(BillRecord(c.getLong(0),c.getString(1),c.getString(2),c.getString(3),c.getString(4),c.getLong(5),c.getString(6),c.getInt(7)==1,c.getString(8)))
        }; return out
    }
    fun saveBill(id:Long,type:String,provider:String,billId:String,paymentId:String,amount:Long,dueDate:String,notes:String) {
        require(type.isNotBlank() && provider.isNotBlank()) { "نوع قبض و نام شرکت خدماتی الزامی است." }
        require(amount>0) { "مبلغ قبض باید بیشتر از صفر باشد." }
        val v=ContentValues().apply { put("type",type);put("provider",provider);put("bill_id",billId);put("payment_id",paymentId);put("amount",amount);put("due_date",dueDate);put("notes",notes) }
        if(id==0L) writableDatabase.insertOrThrow("bills",null,v)
        else {
            val paid=writableDatabase.rawQuery("SELECT paid FROM bills WHERE id=?",arrayOf(id.toString())).use { it.moveToFirst() && it.getInt(0)==1 }
            require(!paid) { "قبض پرداخت‌شده قابل ویرایش نیست." }
            writableDatabase.update("bills",v,"id=?",arrayOf(id.toString()))
        }
    }
    fun deleteBill(id:Long) {
        val d=writableDatabase
        val paid=d.rawQuery("SELECT paid FROM bills WHERE id=?",arrayOf(id.toString())).use { it.moveToFirst() && it.getInt(0)==1 }
        require(!paid) { "قبض پرداخت‌شده برای حفظ سابقه حذف نمی‌شود." }
        d.delete("bills","id=?",arrayOf(id.toString()))
    }
    fun payBill(id:Long,account:String) {
        require(account.isNotBlank()) { "حساب پرداخت را انتخاب کنید." }
        val d=writableDatabase
        d.beginTransaction()
        try {
            val bill=d.rawQuery("SELECT type,provider,amount,paid FROM bills WHERE id=?",arrayOf(id.toString())).use {
                if(it.moveToFirst()) arrayOf(it.getString(0),it.getString(1),it.getLong(2).toString(),it.getInt(3).toString()) else null
            } ?: throw IllegalStateException("قبض پیدا نشد.")
            require(bill[3]!="1") { "این قبض قبلاً پرداخت شده است." }
            val amount=bill[2].toLong()
            val balance=d.rawQuery("SELECT balance FROM accounts WHERE name=?",arrayOf(account)).use { if(it.moveToFirst()) it.getLong(0) else -1L }
            require(balance>=amount) { "موجودی حساب برای پرداخت قبض کافی نیست." }
            d.execSQL("UPDATE accounts SET balance=balance-? WHERE name=?",arrayOf(amount,account))
            d.execSQL("UPDATE bills SET paid=1 WHERE id=?",arrayOf(id))
            val e=ContentValues().apply { put("kind","هزینه");put("amount",amount);put("source",account);put("destination","");put("person",bill[1]);put("note","پرداخت قبض ${bill[0]}");put("created_at",System.currentTimeMillis()) }
            d.insertOrThrow("entries",null,e)
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
    }
    fun addEntry(kind:String, amount:Long, source:String, destination:String, person:String, note:String) {
        val db=writableDatabase
        db.beginTransaction()
        try {
            val v=ContentValues().apply { put("kind",kind); put("amount",amount); put("source",source); put("destination",destination); put("person",person); put("note",note); put("created_at",System.currentTimeMillis()) }
            db.insertOrThrow("entries",null,v)
            fun change(name:String, delta:Long) {
                require(name.isNotBlank()) { "نام حساب مشخص نشده است." }
                db.execSQL("INSERT OR IGNORE INTO accounts(name,balance) VALUES(?,0)", arrayOf(name))
                if(delta < 0) {
                    db.rawQuery("SELECT balance FROM accounts WHERE name=?", arrayOf(name)).use { c ->
                        if(!c.moveToFirst() || c.getLong(0) < -delta)
                            throw IllegalStateException("موجودی حساب برای این عملیات کافی نیست.")
                    }
                }
                db.execSQL("UPDATE accounts SET balance=balance+? WHERE name=?", arrayOf(delta,name))
            }
            fun changePerson(name:String, delta:Long) {
                require(name.isNotBlank()) { "طرف حساب را مشخص کنید." }
                val personId=db.rawQuery("SELECT id FROM people WHERE TRIM(name || ' ' || surname)=? OR name=? ORDER BY CASE WHEN TRIM(name || ' ' || surname)=? THEN 0 ELSE 1 END LIMIT 1",arrayOf(name,name,name)).use { if(it.moveToFirst()) it.getLong(0) else -1L }
                if(personId>=0) db.execSQL("UPDATE people SET balance=balance+? WHERE id=?",arrayOf(delta,personId))
                else {
                    val v=ContentValues().apply { put("name",name);put("balance",delta) }
                    db.insertOrThrow("people",null,v)
                }
            }
            when(kind) {
                "درآمد" -> change(destination.ifBlank { source }, amount)
                "هزینه" -> change(source, -amount)
                "انتقال" -> { change(source,-amount); change(destination,amount) }
                "قرض پرداختی" -> { change(source,-amount); changePerson(person,-amount) }
                "قرض دریافتی" -> { change(destination.ifBlank { source },amount); changePerson(person,amount) }
                "افتتاح حساب" -> change(destination,amount)
                "خرید نسیه" -> changePerson(person,amount)
                "تسویه بدهی" -> { change(source,-amount); changePerson(person,-amount) }
                "دریافت طلب" -> { change(destination,amount); changePerson(person,amount) }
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
    private lateinit var netValue: TextView
    private lateinit var bankValue: TextView
    private lateinit var debtValue: TextView
    private lateinit var creditValue: TextView
    private lateinit var recent: TextView
    private lateinit var speechStatus: TextView
    private lateinit var downloadStatus: TextView
    private lateinit var downloadProgress: ProgressBar
    private val mainHandler=Handler(Looper.getMainLooper())
    private var acceptingSpeech=false
    private val speechRequest=741
    private val onlineSpeechRequest=742
    private var offlineDownloadId:Long=-1L
    private val modelUrl="https://alphacephei.com/vosk/models/vosk-model-small-fa-0.42.zip"
    private var offlineModel: Model? = null
    private var speechService: SpeechService? = null
    private var modelLoading = false
    private val jade=0xFF087653.toInt()
    private val deepJade=0xFF07563F.toInt()
    private val ink=0xFF20352C.toInt()
    private val muted=0xFF718078.toInt()
    private fun dp(v:Int)= (v*resources.displayMetrics.density+0.5f).toInt()
    private fun rounded(color:Int, stroke:Int=0): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(color); cornerRadius=dp(16).toFloat()
            if(stroke!=0) setStroke(dp(1),stroke)
        }
    private fun field(hint:String): EditText = EditText(this).apply {
        this.hint=hint; textSize=16f; setSingleLine(true); setTextColor(ink)
        setHintTextColor(muted); setPadding(dp(14),dp(11),dp(14),dp(11))
        background=rounded(0xFFFFFFFF.toInt(),0xFFDCE7E0.toInt())
        layoutDirection=View.LAYOUT_DIRECTION_RTL
    }
    private fun label(s:String)=TextView(this).apply {
        text=s; textSize=14f; setTextColor(muted); setPadding(0,dp(14),0,dp(5))
        typeface=android.graphics.Typeface.DEFAULT_BOLD
    }
    private fun button(s:String, action:()->Unit)=Button(this).apply {
        text=s; textSize=15f; isAllCaps=false; setTextColor(0xFFFFFFFF.toInt())
        background=rounded(jade); setPadding(dp(12),dp(8),dp(12),dp(8))
        elevation=dp(2).toFloat(); minHeight=dp(48)
        setOnClickListener { action() }
    }
    private fun metricCard(title:String, value:TextView):LinearLayout =
        LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL; setPadding(dp(14),dp(12),dp(14),dp(12))
            background=rounded(0xFFFFFFFF.toInt(),0xFFE2EBE5.toInt())
            addView(TextView(this@MainActivity).apply { text=title; textSize=12f; setTextColor(muted) })
            value.textSize=19f; value.setTextColor(deepJade)
            value.typeface=android.graphics.Typeface.DEFAULT_BOLD
            value.setPadding(0,dp(6),0,0); addView(value)
        }

    private lateinit var parsedPanel: LinearLayout
    private fun page(title:String,subtitle:String=""):Pair<ScrollView,LinearLayout> {
        val root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(16),dp(14),dp(16),dp(28)); layoutDirection=View.LAYOUT_DIRECTION_RTL; setBackgroundColor(0xFFF3F7F4.toInt()) }
        val head=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=android.view.Gravity.CENTER_VERTICAL; setPadding(dp(12),dp(10),dp(12),dp(10)); background=rounded(deepJade) }
        head.addView(TextView(this).apply { text="‹"; textSize=32f; setTextColor(-1); gravity=android.view.Gravity.CENTER; setOnClickListener { showHome() } },LinearLayout.LayoutParams(dp(42),dp(48)))
        val titles=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
        titles.addView(TextView(this).apply { text=title; textSize=21f; setTextColor(-1); typeface=android.graphics.Typeface.DEFAULT_BOLD })
        if(subtitle.isNotBlank()) titles.addView(TextView(this).apply { text=subtitle; textSize=12f; setTextColor(0xFFD5E9DF.toInt()) })
        head.addView(titles); root.addView(head)
        return ScrollView(this).apply { isFillViewport=true; addView(root) } to root
    }
    private fun panel(title:String):LinearLayout = LinearLayout(this).apply {
        orientation=LinearLayout.VERTICAL; setPadding(dp(14),dp(12),dp(14),dp(12)); background=rounded(-1,0xFFE0EAE3.toInt()); elevation=dp(1).toFloat()
        addView(TextView(this@MainActivity).apply { text=title; textSize=15f; setTextColor(deepJade); typeface=android.graphics.Typeface.DEFAULT_BOLD; setPadding(0,0,0,dp(8)) })
    }
    private fun actionRow(title:String,detail:String,action:()->Unit)=LinearLayout(this).apply {
        orientation=LinearLayout.HORIZONTAL; gravity=android.view.Gravity.CENTER_VERTICAL; setPadding(dp(12),dp(12),dp(12),dp(12)); background=rounded(-1,0xFFDCE7E0.toInt())
        val t=LinearLayout(this@MainActivity).apply { orientation=LinearLayout.VERTICAL }
        t.addView(TextView(this@MainActivity).apply { text=title; textSize=15f; setTextColor(ink); typeface=android.graphics.Typeface.DEFAULT_BOLD })
        t.addView(TextView(this@MainActivity).apply { text=detail; textSize=11f; setTextColor(muted); setPadding(0,dp(3),0,0) })
        addView(t,LinearLayout.LayoutParams(0,-2,1f)); addView(TextView(this@MainActivity).apply { text="›"; textSize=27f; setTextColor(jade) })
        setOnClickListener { action() }
    }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState); db=LedgerDb(this)
        window.statusBarColor=deepJade; window.navigationBarColor=0xFFF3F7F4.toInt()
        window.decorView.systemUiVisibility=View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        showHome()
    }
    private fun showHome() {
        val (scroll,root)=page("حساب‌یار AJK","حسابداری شخصی هوشمند • تومان")
        val hero=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; gravity=android.view.Gravity.CENTER; setPadding(dp(16),dp(20),dp(16),dp(20)); background=rounded(deepJade) }
        hero.addView(TextView(this).apply { text="AJK"; textSize=38f; setTextColor(-1); typeface=android.graphics.Typeface.DEFAULT_BOLD; gravity=android.view.Gravity.CENTER })
        hero.addView(TextView(this).apply { text="حسابداری شخصی هوشمند"; textSize=14f; setTextColor(0xFFD5E9DF.toInt()); gravity=android.view.Gravity.CENTER })
        root.addView(hero); root.addView(label("نمای کلی دارایی"))
        netValue=TextView(this); bankValue=TextView(this); debtValue=TextView(this); creditValue=TextView(this)
        val r1=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL }
        r1.addView(metricCard("دارایی خالص",netValue),LinearLayout.LayoutParams(0,-2,1f).apply{marginEnd=dp(5)})
        r1.addView(metricCard("موجودی بانک‌ها",bankValue),LinearLayout.LayoutParams(0,-2,1f).apply{marginStart=dp(5)})
        root.addView(r1)
        val r2=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; setPadding(0,dp(8),0,0) }
        r2.addView(metricCard("بدهی من",debtValue),LinearLayout.LayoutParams(0,-2,1f).apply{marginEnd=dp(5)})
        r2.addView(metricCard("طلب من",creditValue),LinearLayout.LayoutParams(0,-2,1f).apply{marginStart=dp(5)})
        root.addView(r2); root.addView(label("عملیات اصلی"))
        root.addView(actionRow("🎙 فرمان صوتی","ثبت فرمان در صفحه جداگانه",::showVoicePage))
        root.addView(actionRow("🏦 مدیریت بانک‌ها","ثبت و ویرایش بانک و حساب",::showAccountsPage))
        root.addView(actionRow("👥 مدیریت اشخاص","افراد، فروشگاه‌ها، بدهی و طلب",::showPeoplePage))
        root.addView(actionRow("🧾 قبوض و پرداخت‌ها","آب، برق، گاز، تلفن و اینترنت",::showBillsPage))
        root.addView(actionRow("↔ ثبت تراکنش","درآمد، هزینه، انتقال و قرض",::showTransactionPage))
        root.addView(actionRow("📊 مدیریت گزارش‌ها","گزارش مالی، گردش حساب و طرف‌حساب‌ها",::showReportsPage))
        root.addView(label("آخرین تراکنش‌ها"))
        recent=TextView(this).apply { textSize=13f; setTextColor(ink); setPadding(dp(12),dp(12),dp(12),dp(12)); background=rounded(-1,0xFFE0EAE3.toInt()) }
        root.addView(recent); setContentView(scroll); refresh()
    }
    private fun entryFields(target:LinearLayout) {
        kind=Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,listOf("درآمد","هزینه","انتقال","قرض پرداختی","قرض دریافتی","تسویه بدهی","دریافت طلب","افتتاح حساب","خرید نسیه")); background=rounded(-1,0xFFDCE7E0.toInt()) }
        amount=field("مبلغ به تومان"); source=field("حساب مبدأ"); destination=field("حساب مقصد"); person=field("شخص یا فروشگاه"); note=field("توضیحات")
        target.addView(label("نوع عملیات")); target.addView(kind)
        target.addView(label("مبلغ (تومان)")); target.addView(amount)
        target.addView(label("حساب مبدأ")); target.addView(source)
        target.addView(label("حساب مقصد")); target.addView(destination)
        target.addView(label("شخص یا فروشگاه")); target.addView(person)
        target.addView(label("توضیحات")); target.addView(note)
        target.addView(button("✓ تأیید و ثبت تراکنش",::saveEntry))
    }
    private fun showTransactionPage() {
        val (scroll,root)=page("ثبت تراکنش","فرم مستقل ثبت عملیات مالی")
        val card=panel("اطلاعات تراکنش"); entryFields(card); root.addView(card); setContentView(scroll)
    }
    private fun showVoicePage() {
        val (scroll,root)=page("فرمان صوتی فارسی","تشخیص آنلاین یا آفلاین")
        val settings=panel("تنظیمات دستیار")
        speechMode=Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,listOf("آنلاین","آفلاین")); background=rounded(-1,0xFFDCE7E0.toInt()) }
        settings.addView(label("روش تشخیص")); settings.addView(speechMode)
        downloadStatus=label("وضعیت بسته آفلاین: بررسی نشده"); settings.addView(downloadStatus)
        downloadProgress=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply { max=100; visibility=View.GONE }
        settings.addView(downloadProgress,LinearLayout.LayoutParams(-1,-2))
        settings.addView(button("دریافت و آماده‌سازی بسته صوتی آفلاین",::downloadOrPrepareModel))
        root.addView(settings)
        val voice=panel("فرمان خود را بیان یا تایپ کنید")
        command=field("مثال: پنج میلیون تومان به حساب مهر واریز کن"); voice.addView(command)
        speechStatus=label("میکروفون آماده است"); voice.addView(speechStatus)
        voice.addView(button("🎙 شروع / توقف شنیدن فرمان",::listen))
        voice.addView(button("تجزیه فرمان و نمایش کادرهای ویرایش",::parseCommand))
        root.addView(voice)
        parsedPanel=panel("بررسی و ویرایش عملیات")
        entryFields(parsedPanel); parsedPanel.visibility=View.GONE; root.addView(parsedPanel)
        setContentView(scroll)
        downloadStatus.text=if(modelDirectory().isDirectory && File(modelDirectory(),"am").isDirectory) "بسته آفلاین نصب و آماده است" else "بسته آفلاین نیازمند دریافت است"
        offlineDownloadId=getSharedPreferences("speech",MODE_PRIVATE).getLong("download_id",-1L)
        if(offlineDownloadId!=-1L) mainHandler.post(downloadPoll)
    }
    private fun showAccountsPage() {
        val (scroll,root)=page("مدیریت بانک‌ها","حساب‌ها و موجودی‌ها")
        root.addView(button("＋ افزودن بانک یا حساب") { showAccountFormPage(null) })
        db.accountRecords().forEach { r ->
            val card=panel(r.name)
            card.addView(TextView(this).apply { text=(r.bank+"  •  "+r.accountNo); textSize=12f; setTextColor(muted) })
            card.addView(TextView(this).apply { text=NumberFormat.getNumberInstance(Locale("fa","IR")).format(r.balance)+" تومان"; textSize=19f; setTextColor(deepJade) })
            card.addView(button("ویرایش") { showAccountFormPage(r) }); card.addView(button("حذف") { confirmDeleteAccount(r) }); root.addView(card)
        }
        setContentView(scroll)
    }
    private fun confirmDeleteAccount(r:AccountRecord) {
        AlertDialog.Builder(this).setMessage("حساب "+r.name+" حذف شود؟")
            .setPositiveButton("حذف") { _,_ -> try { db.deleteAccount(r.id); showAccountsPage() } catch(e:Exception) { Toast.makeText(this,e.message,Toast.LENGTH_LONG).show() } }
            .setNegativeButton("انصراف",null).show()
    }
    private fun showAccountFormPage(r:AccountRecord?) {
        val (scroll,root)=page(if(r==null)"افزودن حساب" else "ویرایش حساب","مشخصات بانک و حساب")
        val card=panel("اطلاعات حساب")
        val name=field("نام نمایشی حساب"); val bank=field("نام بانک"); val acc=field("شماره حساب"); val cardNo=field("شماره کارت")
        val bal=field("موجودی افتتاحیه به تومان").apply{inputType=android.text.InputType.TYPE_CLASS_NUMBER}
        val notes=field("یادداشت")
        name.setText(r?.name.orEmpty()); bank.setText(r?.bank.orEmpty()); acc.setText(r?.accountNo.orEmpty()); cardNo.setText(r?.cardNo.orEmpty()); notes.setText(r?.notes.orEmpty())
        if(r!=null){bal.setText(r.balance.toString());bal.isEnabled=false}
        inputLabel(card,"نام حساب",name);inputLabel(card,"نام بانک",bank);inputLabel(card,"شماره حساب",acc);inputLabel(card,"شماره کارت",cardNo);inputLabel(card,"موجودی",bal);inputLabel(card,"توضیحات",notes)
        card.addView(button("ذخیره") { try { val n=if(r==null) normalized(bal.text.toString()).toLongOrNull()?:0L else r.balance; require(n>=0); db.saveAccount(r?.id?:0L,name.text.toString().trim(),bank.text.toString().trim(),acc.text.toString().trim(),cardNo.text.toString().trim(),n,notes.text.toString().trim()); showAccountsPage() } catch(e:Exception){Toast.makeText(this,e.message,Toast.LENGTH_LONG).show()} })
        root.addView(card);setContentView(scroll)
    }
    private fun showPeoplePage() {
        val (scroll,root)=page("مدیریت اشخاص","افراد، فروشگاه‌ها و طرف‌حساب‌ها")
        root.addView(button("＋ افزودن شخص یا فروشگاه") { showPersonFormPage(null) })
        db.personRecords().forEach { r ->
            val full=(r.name+" "+r.surname).trim(); val state=if(r.balance>0)"بدهکار به من" else if(r.balance<0)"من بدهکارم" else "تسویه"
            val card=panel(full); card.addView(TextView(this).apply{text=(r.phone+"  •  "+state);textSize=12f;setTextColor(muted)})
            card.addView(button("ویرایش") { showPersonFormPage(r) }); card.addView(button("حذف") { confirmDeletePerson(r) });root.addView(card)
        }
        setContentView(scroll)
    }
    private fun confirmDeletePerson(r:PersonRecord) {
        AlertDialog.Builder(this).setMessage("شخص "+r.name+" حذف شود؟").setPositiveButton("حذف"){_,_->try{db.deletePerson(r.id);showPeoplePage()}catch(e:Exception){Toast.makeText(this,e.message,Toast.LENGTH_LONG).show()}}.setNegativeButton("انصراف",null).show()
    }
    private fun showPersonFormPage(r:PersonRecord?) {
        val (scroll,root)=page(if(r==null)"افزودن شخص" else "ویرایش شخص","مشخصات و اطلاعات تماس")
        val card=panel("اطلاعات شخص")
        val name=field("نام");val surname=field("نام خانوادگی");val phone=field("شماره تماس");val cardNo=field("شماره کارت");val address=field("نشانی");val notes=field("یادداشت")
        name.setText(r?.name.orEmpty());surname.setText(r?.surname.orEmpty());phone.setText(r?.phone.orEmpty());cardNo.setText(r?.cardNo.orEmpty());address.setText(r?.address.orEmpty());notes.setText(r?.notes.orEmpty())
        inputLabel(card,"نام",name);inputLabel(card,"نام خانوادگی",surname);inputLabel(card,"تلفن",phone);inputLabel(card,"شماره کارت",cardNo);inputLabel(card,"نشانی",address);inputLabel(card,"یادداشت",notes)
        card.addView(button("ذخیره") { try{db.savePerson(r?.id?:0L,name.text.toString().trim(),surname.text.toString().trim(),phone.text.toString().trim(),cardNo.text.toString().trim(),address.text.toString().trim(),notes.text.toString().trim());showPeoplePage()}catch(e:Exception){Toast.makeText(this,e.message,Toast.LENGTH_LONG).show()} })
        root.addView(card);setContentView(scroll)
    }
    private fun showBillsPage() {
        val (scroll,root)=page("قبوض و پرداخت‌ها","آب، برق، گاز، تلفن، اینترنت و سایر")
        root.addView(button("＋ ثبت قبض جدید") { showBillFormPage(null) })
        db.billRecords().forEach { r ->
            val card=panel(r.type+" • "+r.provider)
            card.addView(TextView(this).apply{text=(if(r.paid)"پرداخت‌شده" else "پرداخت‌نشده")+"  •  "+NumberFormat.getNumberInstance(Locale("fa","IR")).format(r.amount)+" تومان";textSize=12f;setTextColor(muted)})
            if(!r.paid){card.addView(button("ویرایش") { showBillFormPage(r) });card.addView(button("پرداخت") { showPayBill(r) });card.addView(button("حذف") { try{db.deleteBill(r.id);showBillsPage()}catch(e:Exception){Toast.makeText(this@MainActivity,e.message,Toast.LENGTH_LONG).show()} })}
            root.addView(card)
        }
        setContentView(scroll)
    }
    private fun showBillFormPage(r:BillRecord?) {
        val (scroll,root)=page(if(r==null)"ثبت قبض" else "ویرایش قبض","اطلاعات قبض و سررسید")
        val card=panel("مشخصات قبض")
        val types=listOf("آب","برق","گاز","تلفن ثابت","تلفن همراه","اینترنت","شارژ ساختمان","عوارض","سایر")
        val type=Spinner(this).apply{adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,types)}
        val provider=field("شرکت خدماتی");val billId=field("شناسه قبض");val paymentId=field("شناسه پرداخت");val amountField=field("مبلغ به تومان").apply{inputType=android.text.InputType.TYPE_CLASS_NUMBER};val due=field("تاریخ سررسید");val notes=field("توضیحات")
        if(r!=null){type.setSelection(types.indexOf(r.type).coerceAtLeast(0));provider.setText(r.provider);billId.setText(r.billId);paymentId.setText(r.paymentId);amountField.setText(r.amount.toString());due.setText(r.dueDate);notes.setText(r.notes)}
        card.addView(label("نوع قبض"));card.addView(type);inputLabel(card,"شرکت خدماتی",provider);inputLabel(card,"شناسه قبض",billId);inputLabel(card,"شناسه پرداخت",paymentId);inputLabel(card,"مبلغ (تومان)",amountField);inputLabel(card,"سررسید",due);inputLabel(card,"توضیحات",notes)
        card.addView(button("ذخیره قبض") { try{db.saveBill(r?.id?:0L,type.selectedItem.toString(),provider.text.toString().trim(),billId.text.toString().trim(),paymentId.text.toString().trim(),normalized(amountField.text.toString()).toLongOrNull()?:0L,due.text.toString().trim(),notes.text.toString().trim());showBillsPage()}catch(e:Exception){Toast.makeText(this,e.message,Toast.LENGTH_LONG).show()} })
        root.addView(card);setContentView(scroll)
    }
    private fun formColumn():LinearLayout = LinearLayout(this).apply {
        orientation=LinearLayout.VERTICAL
        setPadding(dp(18),dp(8),dp(18),dp(8))
        layoutDirection=View.LAYOUT_DIRECTION_RTL
    }
    private fun formScroll(content:LinearLayout):ScrollView = ScrollView(this).apply {
        addView(content); isFillViewport=false
    }
    private fun inputLabel(box:LinearLayout,title:String,input:EditText) {
        box.addView(label(title)); box.addView(input)
    }
    private fun showAccounts() {
        val records=db.accountRecords()
        val rows=records.map { r ->
            val bank=r.bank.ifBlank { "حساب عمومی" }
            "$bank  •  ${r.name}  •  ${NumberFormat.getNumberInstance(Locale("fa","IR")).format(r.balance)} تومان"
        }.toTypedArray()
        AlertDialog.Builder(this).setTitle("بانک‌ها و حساب‌ها")
            .setItems(rows) { _,which -> showAccountActions(records[which]) }
            .setPositiveButton("افزودن حساب") { _,_ -> showAccountForm(null) }
            .setNegativeButton("بستن",null).show()
    }
    private fun showAccountActions(r:AccountRecord) {
        AlertDialog.Builder(this).setTitle(r.name)
            .setItems(arrayOf("ویرایش اطلاعات","حذف حساب")) { _,which ->
                if(which==0) showAccountForm(r)
                else AlertDialog.Builder(this).setMessage("حساب «${r.name}» حذف شود؟ حذف فقط در صورت نداشتن موجودی و سابقه تراکنش ممکن است.")
                    .setPositiveButton("حذف") { _,_ ->
                        try { db.deleteAccount(r.id); refresh(); showAccounts() }
                        catch(e:Exception) { Toast.makeText(this,e.message,Toast.LENGTH_LONG).show() }
                    }.setNegativeButton("انصراف",null).show()
            }.setNegativeButton("بازگشت",null).show()
    }
    private fun showAccountForm(r:AccountRecord?) {
        val box=formColumn()
        val name=field("نام نمایشی حساب؛ مانند ملت اصلی")
        val bank=field("نام بانک؛ برای حساب نقدی خالی بگذارید")
        val acc=field("شماره حساب")
        val card=field("شماره کارت")
        val balance=field("موجودی افتتاحیه به تومان")
        val notes=field("یادداشت")
        name.setText(r?.name.orEmpty()); bank.setText(r?.bank.orEmpty()); acc.setText(r?.accountNo.orEmpty())
        card.setText(r?.cardNo.orEmpty()); notes.setText(r?.notes.orEmpty())
        if(r==null) { balance.inputType=android.text.InputType.TYPE_CLASS_NUMBER }
        else { balance.setText(NumberFormat.getNumberInstance(Locale("en","US")).format(r.balance)); balance.isEnabled=false; balance.hint="موجودی از تراکنش‌ها محاسبه می‌شود" }
        inputLabel(box,"نام حساب",name); inputLabel(box,"نام بانک",bank); inputLabel(box,"شماره حساب",acc)
        inputLabel(box,"شماره کارت",card); inputLabel(box,if(r==null) "موجودی اولیه (تومان)" else "موجودی فعلی (غیرقابل ویرایش در این بخش)",balance)
        inputLabel(box,"توضیحات",notes)
        val dlg=AlertDialog.Builder(this).setTitle(if(r==null) "افزودن بانک یا حساب" else "ویرایش حساب")
            .setView(formScroll(box)).setPositiveButton("ذخیره",null).setNegativeButton("انصراف",null).create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val opening=if(r==null) normalized(balance.text.toString()).toLongOrNull() ?: 0L else r.balance
                try {
                    require(opening>=0) { "موجودی اولیه نمی‌تواند منفی باشد." }
                    db.saveAccount(r?.id ?: 0L,name.text.toString().trim(),bank.text.toString().trim(),acc.text.toString().trim(),card.text.toString().trim(),opening,notes.text.toString().trim())
                    dlg.dismiss(); refresh(); Toast.makeText(this,"اطلاعات حساب ذخیره شد.",Toast.LENGTH_SHORT).show()
                } catch(e:Exception) { Toast.makeText(this,e.message ?: "ذخیره حساب ناموفق بود.",Toast.LENGTH_LONG).show() }
            }
        }
        dlg.show()
    }
    private fun showPeople() {
        val records=db.personRecords()
        val rows=records.map { r ->
            val full=(r.name+" "+r.surname).trim()
            val amount=NumberFormat.getNumberInstance(Locale("fa","IR")).format(kotlin.math.abs(r.balance))
            val state=when { r.balance>0 -> "بدهکار به من"; r.balance<0 -> "من بدهکارم"; else -> "تسویه" }
            "$full  •  $state: $amount تومان"
        }.toTypedArray()
        AlertDialog.Builder(this).setTitle("اشخاص و طرف‌حساب‌ها")
            .setItems(rows) { _,which -> showPersonActions(records[which]) }
            .setPositiveButton("افزودن شخص") { _,_ -> showPersonForm(null) }
            .setNegativeButton("بستن",null).show()
    }
    private fun showPersonActions(r:PersonRecord) {
        val full=(r.name+" "+r.surname).trim()
        AlertDialog.Builder(this).setTitle(full)
            .setItems(arrayOf("ویرایش اطلاعات","حذف شخص")) { _,which ->
                if(which==0) showPersonForm(r)
                else AlertDialog.Builder(this).setMessage("شخص «$full» حذف شود؟ سابقه و مانده مالی مانع حذف خواهند شد.")
                    .setPositiveButton("حذف") { _,_ ->
                        try { db.deletePerson(r.id); showPeople() }
                        catch(e:Exception) { Toast.makeText(this,e.message,Toast.LENGTH_LONG).show() }
                    }.setNegativeButton("انصراف",null).show()
            }.setNegativeButton("بازگشت",null).show()
    }
    private fun showPersonForm(r:PersonRecord?) {
        val box=formColumn()
        val name=field("نام")
        val surname=field("نام خانوادگی")
        val phone=field("شماره تماس")
        val card=field("شماره کارت")
        val address=field("نشانی")
        val notes=field("یادداشت")
        name.setText(r?.name.orEmpty()); surname.setText(r?.surname.orEmpty()); phone.setText(r?.phone.orEmpty())
        card.setText(r?.cardNo.orEmpty()); address.setText(r?.address.orEmpty()); notes.setText(r?.notes.orEmpty())
        inputLabel(box,"نام",name); inputLabel(box,"نام خانوادگی",surname); inputLabel(box,"شماره تماس",phone)
        inputLabel(box,"شماره کارت",card); inputLabel(box,"نشانی",address); inputLabel(box,"توضیحات",notes)
        val dlg=AlertDialog.Builder(this).setTitle(if(r==null) "افزودن شخص" else "ویرایش شخص")
            .setView(formScroll(box)).setPositiveButton("ذخیره",null).setNegativeButton("انصراف",null).create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    db.savePerson(r?.id ?: 0L,name.text.toString().trim(),surname.text.toString().trim(),phone.text.toString().trim(),card.text.toString().trim(),address.text.toString().trim(),notes.text.toString().trim())
                    dlg.dismiss(); Toast.makeText(this,"اطلاعات شخص ذخیره شد.",Toast.LENGTH_SHORT).show()
                } catch(e:Exception) { Toast.makeText(this,e.message ?: "ذخیره شخص ناموفق بود.",Toast.LENGTH_LONG).show() }
            }
        }
        dlg.show()
    }
    private fun showBills() {
        val records=db.billRecords()
        val rows=records.map { r ->
            val status=if(r.paid) "پرداخت‌شده" else "پرداخت‌نشده"
            "$status  •  ${r.type} - ${r.provider}  •  ${NumberFormat.getNumberInstance(Locale("fa","IR")).format(r.amount)} تومان"
        }.toTypedArray()
        AlertDialog.Builder(this).setTitle("قبوض آب، برق، گاز، تلفن و سایر")
            .setItems(rows) { _,which -> showBillActions(records[which]) }
            .setPositiveButton("ثبت قبض") { _,_ -> showBillForm(null) }
            .setNegativeButton("بستن",null).show()
    }
    private fun showBillActions(r:BillRecord) {
        val choices=if(r.paid) arrayOf("مشاهده جزئیات") else arrayOf("ویرایش قبض","پرداخت از حساب","حذف قبض")
        AlertDialog.Builder(this).setTitle("${r.type} - ${r.provider}")
            .setItems(choices) { _,which ->
                if(r.paid) {
                    AlertDialog.Builder(this).setMessage("وضعیت: پرداخت‌شده\nشناسه قبض: ${r.billId}\nشناسه پرداخت: ${r.paymentId}\nمبلغ: ${r.amount} تومان\nسررسید: ${r.dueDate}")
                        .setPositiveButton("بستن",null).show()
                } else when(which) {
                    0 -> showBillForm(r)
                    1 -> showPayBill(r)
                    2 -> AlertDialog.Builder(this).setMessage("این قبض حذف شود؟")
                        .setPositiveButton("حذف") { _,_ ->
                            try { db.deleteBill(r.id); showBills() }
                            catch(e:Exception) { Toast.makeText(this,e.message,Toast.LENGTH_LONG).show() }
                        }.setNegativeButton("انصراف",null).show()
                }
            }.setNegativeButton("بازگشت",null).show()
    }
    private fun showBillForm(r:BillRecord?) {
        val box=formColumn()
        val types=listOf("آب","برق","گاز","تلفن ثابت","تلفن همراه","اینترنت","شارژ ساختمان","عوارض","سایر")
        val type=Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,types) }
        val provider=field("نام شرکت یا ارائه‌دهنده خدمت")
        val billId=field("شناسه قبض")
        val paymentId=field("شناسه پرداخت")
        val amountField=field("مبلغ قبض به تومان").apply { inputType=android.text.InputType.TYPE_CLASS_NUMBER }
        val due=field("تاریخ سررسید؛ نمونه ۱۴۰۵/۰۲/۱۵")
        val notes=field("توضیحات")
        if(r!=null) {
            type.setSelection(types.indexOf(r.type).coerceAtLeast(0)); provider.setText(r.provider)
            billId.setText(r.billId); paymentId.setText(r.paymentId)
            amountField.setText(r.amount.toString()); due.setText(r.dueDate); notes.setText(r.notes)
        }
        box.addView(label("نوع قبض")); box.addView(type)
        inputLabel(box,"شرکت خدماتی",provider); inputLabel(box,"شناسه قبض",billId)
        inputLabel(box,"شناسه پرداخت",paymentId); inputLabel(box,"مبلغ (تومان)",amountField)
        inputLabel(box,"تاریخ سررسید",due); inputLabel(box,"توضیحات",notes)
        val dlg=AlertDialog.Builder(this).setTitle(if(r==null) "ثبت قبض جدید" else "ویرایش قبض")
            .setView(formScroll(box)).setPositiveButton("ذخیره",null).setNegativeButton("انصراف",null).create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value=normalized(amountField.text.toString()).toLongOrNull() ?: 0L
                try {
                    db.saveBill(r?.id ?: 0L,type.selectedItem.toString(),provider.text.toString().trim(),billId.text.toString().trim(),paymentId.text.toString().trim(),value,due.text.toString().trim(),notes.text.toString().trim())
                    dlg.dismiss(); Toast.makeText(this,"قبض ذخیره شد.",Toast.LENGTH_SHORT).show()
                } catch(e:Exception) { Toast.makeText(this,e.message ?: "ذخیره قبض ناموفق بود.",Toast.LENGTH_LONG).show() }
            }
        }
        dlg.show()
    }
    private fun showPayBill(r:BillRecord) {
        val accounts=db.accounts()
        if(accounts.isEmpty()) { Toast.makeText(this,"ابتدا یک حساب بانکی ثبت کنید.",Toast.LENGTH_LONG).show(); return }
        val spinner=Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,accounts) }
        AlertDialog.Builder(this).setTitle("پرداخت قبض از کدام حساب؟").setView(spinner)
            .setPositiveButton("پرداخت و ثبت هزینه") { _,_ ->
                try { db.payBill(r.id,spinner.selectedItem.toString()); refresh(); Toast.makeText(this,"قبض پرداخت شد و هزینه در دفتر ثبت شد.",Toast.LENGTH_LONG).show() }
                catch(e:Exception) { Toast.makeText(this,e.message,Toast.LENGTH_LONG).show() }
            }.setNegativeButton("انصراف",null).show()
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
    private val downloadPoll=object:Runnable {
        override fun run() {
            if(offlineDownloadId!=-1L) {
                val pending=checkDownloadStatus()
                if(pending) mainHandler.postDelayed(this,900L)
            }
        }
    }
    private fun downloadOrPrepareModel() {
        if(modelDirectory().isDirectory && File(modelDirectory(),"am").isDirectory && File(modelDirectory(),"conf").isDirectory) {
            downloadStatus.text="وضعیت بسته آفلاین: نصب‌شده؛ آماده بارگذاری موتور گفتار"
            downloadProgress.progress=100
            downloadProgress.visibility=View.VISIBLE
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
            downloadProgress.visibility=View.VISIBLE
            downloadProgress.isIndeterminate=true
            downloadStatus.text="وضعیت بسته آفلاین: دانلود آغاز شد؛ در حال اتصال…"
            mainHandler.removeCallbacks(downloadPoll)
            mainHandler.post(downloadPoll)
            Toast.makeText(this,"دانلود بسته آغاز شد؛ وضعیت و پیشرفت در همین صفحه نمایش داده می‌شود.",Toast.LENGTH_LONG).show()
        } catch(e:Exception) {
            downloadStatus.text="خطا در شروع دانلود: ${e.message}"
            downloadProgress.isIndeterminate=false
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
                    val pct=if(total>0) (sofar*100/total).toInt().coerceIn(0,100) else 0
                    downloadProgress.visibility=View.VISIBLE
                    downloadProgress.isIndeterminate=total<=0
                    downloadProgress.progress=pct
                    val mb=sofar/(1024*1024)
                    val totalMb=if(total>0) " / ${total/(1024*1024)} مگابایت" else ""
                    downloadStatus.text="در حال دانلود بسته گفتار فارسی: $pct٪  ($mb$totalMb)"
                    return true
                }
                DownloadManager.STATUS_SUCCESSFUL -> {
                    val file=downloadFile()
                    offlineDownloadId=-1L
                    getSharedPreferences("speech",MODE_PRIVATE).edit().remove("download_id").apply()
                    downloadProgress.isIndeterminate=true
                    downloadStatus.text="دانلود کامل شد؛ در حال استخراج و بررسی فایل…"
                    if(file.exists() && file.length()>0) extractOfflineModel(file)
                    else {
                        downloadProgress.isIndeterminate=false
                        downloadStatus.text="خطا: فایل دانلودشده پیدا نشد؛ دوباره دریافت کنید."
                        Toast.makeText(this,"فایل دانلودشده پیدا نشد؛ دوباره دانلود کنید.",Toast.LENGTH_LONG).show()
                    }
                    return false
                }
                DownloadManager.STATUS_FAILED -> {
                    val reason=cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                    downloadProgress.isIndeterminate=false
                    downloadProgress.progress=0
                    downloadStatus.text="دانلود ناموفق بود (کد $reason). اتصال را بررسی و دوباره تلاش کنید."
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
                    downloadProgress.isIndeterminate=false
                    downloadProgress.progress=100
                    downloadStatus.text="استخراج کامل شد؛ در حال بارگذاری موتور تشخیص گفتار…"
                    Toast.makeText(this,"فایل استخراج شد؛ در حال آماده‌سازی موتور گفتار…",Toast.LENGTH_LONG).show()
                    val loaded=loadOfflineModel()
                    downloadStatus.text=if(loaded) "بسته فارسی نصب و موتور گفتار با موفقیت بارگذاری شد." else "فایل استخراج شد، اما بارگذاری موتور گفتار ناموفق بود."
                    speechStatus.text=if(loaded) "وضعیت میکروفون: آماده شنیدن آفلاین" else "وضعیت میکروفون: موتور گفتار بارگذاری نشد"
                }
            } catch(e:Exception) {
                runOnUiThread {
                    downloadProgress.isIndeterminate=false
                    downloadStatus.text="آماده‌سازی مدل ناموفق بود: ${e.message}"
                    Toast.makeText(this,"آماده‌سازی مدل ناموفق بود: ${e.message}",Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }
    private fun loadOfflineModel():Boolean {
        if(offlineModel!=null) return true
        val dir=modelDirectory()
        if(!File(dir,"am").isDirectory || !File(dir,"conf").isDirectory) {
            downloadStatus.text="مدل ناقص است؛ بسته گفتار را دوباره دریافت کنید."
            return false
        }
        return try {
            offlineModel=Model(dir.absolutePath)
            downloadStatus.text="موتور تشخیص گفتار فارسی بارگذاری شد."
            true
        } catch(e:Exception) {
            downloadStatus.text="خطا در بارگذاری مدل: ${e.message}"
            Toast.makeText(this,"بارگذاری مدل آفلاین ناموفق بود: ${e.message}",Toast.LENGTH_LONG).show()
            false
        }
    }
    private fun startOfflineListening() {
        if(speechService!=null) {
            speechStatus.text="وضعیت میکروفون: توقف شنیدن درخواست شد"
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
            acceptingSpeech=false
            val recognizer=Recognizer(offlineModel!!,16000.0f)
            speechService=SpeechService(recognizer,16000.0f)
            speechService?.startListening(this)
            speechStatus.text="🎙 میکروفون فعال است؛ اکنون فرمان فارسی را بیان کنید."
            Toast.makeText(this,"میکروفون فعال شد؛ فرمان فارسی را بیان کنید.",Toast.LENGTH_LONG).show()
        } catch(e:Exception) {
            speechService=null
            speechStatus.text="خطا در راه‌اندازی میکروفون: ${e.message}"
            Toast.makeText(this,"خطا در راه‌اندازی تشخیص گفتار آفلاین: ${e.message}",Toast.LENGTH_LONG).show()
        }
    }
    private fun speechText(hypothesis:String):String {
        return try { JSONObject(hypothesis).optString("text","").trim() } catch(_:Exception) { hypothesis.trim() }
    }
    // Vosk may deliver a completed utterance through onResult before onFinalResult.
    // Handle both callbacks; the guard prevents duplicate delivery.
    override fun onResult(hypothesis:String) { acceptSpeech(hypothesis) }
    override fun onFinalResult(hypothesis:String) { acceptSpeech(hypothesis) }
    override fun onPartialResult(hypothesis:String) {
        val partial=try { JSONObject(hypothesis).optString("partial","").trim() } catch(_:Exception) { "" }
        if(partial.isNotBlank()) runOnUiThread {
            if(speechService!=null) speechStatus.text="🎙 در حال شنیدن: $partial"
        }
    }
    private fun acceptSpeech(hypothesis:String) {
        val spoken=speechText(hypothesis)
        if(spoken.isNotBlank() && !acceptingSpeech) {
            acceptingSpeech=true
            runOnUiThread {
                command.setText(spoken)
                speechStatus.text="گفتار دریافت شد؛ در حال تجزیه فرمان…"
                parseCommand()
                speechStatus.text="فرمان دریافت شد؛ کادرها را بررسی و ویرایش کنید."
                speechService?.stop()
                speechService?.shutdown()
                speechService=null
            }
        }
    }
    override fun onError(e:Exception) {
        runOnUiThread {
            speechService?.shutdown()
            speechService=null
            speechStatus.text="خطای تشخیص گفتار: ${e.message}"
            Toast.makeText(this,"خطای تشخیص گفتار آفلاین: ${e.message}",Toast.LENGTH_LONG).show()
        }
    }
    override fun onTimeout() {
        runOnUiThread {
            speechService?.stop()
            speechService?.shutdown()
            speechService=null
            speechStatus.text="زمان شنیدن تمام شد؛ دوباره دکمه میکروفون را بزنید."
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
            else {
                speechStatus.text="دسترسی میکروفون رد شده است؛ از تنظیمات برنامه اجازه میکروفون بدهید."
                Toast.makeText(this,"برای فرمان صوتی، اجازه استفاده از میکروفون لازم است.",Toast.LENGTH_LONG).show()
            }
        }
    }
    override fun onDestroy() {
        mainHandler.removeCallbacks(downloadPoll)
        speechService?.stop()
        speechService?.shutdown()
        offlineModel?.close()
        super.onDestroy()
    }
    private fun jalaliDate(millis:Long):String {
        val c=java.util.Calendar.getInstance().apply { timeInMillis=millis }
        val gy=c.get(java.util.Calendar.YEAR)
        val gm=c.get(java.util.Calendar.MONTH)+1
        val gd=c.get(java.util.Calendar.DAY_OF_MONTH)
        val gdm=intArrayOf(31,if(gy%4==0 && (gy%100!=0 || gy%400==0)) 29 else 28,31,30,31,30,31,31,30,31,30,31)
        val y=gy-1600
        val m=gm-1
        val d=gd-1
        var dayNo=365*y+(y+3)/4-(y+99)/100+(y+399)/400
        for(i in 0 until m) dayNo+=gdm[i]
        if(m>1 && (gy%4==0 && (gy%100!=0 || gy%400==0))) dayNo--
        dayNo+=d
        var jDay=dayNo-79
        val cycle=jDay/12053
        jDay%=12053
        var jy=979+33*cycle+4*(jDay/1461)
        jDay%=1461
        if(jDay>=366) {
            jy+=(jDay-1)/365
            jDay=(jDay-1)%365
        }
        val jm: Int
        val jd: Int
        if(jDay<186) {
            jm=1+jDay/31
            jd=1+jDay%31
        } else {
            jm=7+(jDay-186)/30
            jd=1+(jDay-186)%30
        }
        val nf=NumberFormat.getIntegerInstance(Locale("fa","IR"))
        return "\${nf.format(jy)}/\${nf.format(jm).padStart(2,'۰')}/\${nf.format(jd).padStart(2,'۰')}"
    }

    private fun showReportsPage() {
        val (scroll,root)=page("مدیریت گزارش‌ها","گزارش‌های مالی بر اساس تراکنش‌های ثبت‌شده")
        val filters=panel("فیلتر گزارش")
        val period=Spinner(this).apply {
            adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,
                listOf("کل دوره","امروز","۳۰ روز اخیر","۳۶۵ روز اخیر"))
            background=rounded(-1,0xFFDCE7E0.toInt())
        }
        val typeFilter=Spinner(this).apply {
            adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,
                listOf("همه عملیات","درآمد","هزینه","انتقال","قرض پرداختی","قرض دریافتی","تسویه بدهی","دریافت طلب","خرید نسیه","افتتاح حساب"))
            background=rounded(-1,0xFFDCE7E0.toInt())
        }
        val accountFilter=Spinner(this).apply {
            adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,
                listOf("همه حساب‌ها")+db.accounts())
            background=rounded(-1,0xFFDCE7E0.toInt())
        }
        val personFilter=field("نام شخص یا فروشگاه (اختیاری)")
        filters.addView(label("بازه زمانی"));filters.addView(period)
        filters.addView(label("نوع عملیات"));filters.addView(typeFilter)
        filters.addView(label("حساب بانکی"));filters.addView(accountFilter)
        filters.addView(label("طرف حساب"));filters.addView(personFilter)
        root.addView(filters)

        val summary=panel("خلاصه گزارش")
        val summaryText=TextView(this).apply {
            textSize=14f;setTextColor(ink);setPadding(0,dp(4),0,dp(4))
        }
        summary.addView(summaryText)
        root.addView(summary)

        val listPanel=panel("ریز تراکنش‌ها")
        val listText=TextView(this).apply {
            textSize=13f;setTextColor(ink);setPadding(0,dp(4),0,dp(4))
        }
        listPanel.addView(listText)
        root.addView(listPanel)

        fun refreshReport() {
            val where=mutableListOf("1=1")
            val args=mutableListOf<String>()
            val now=System.currentTimeMillis()
            val start=when(period.selectedItemPosition) {
                1 -> java.util.Calendar.getInstance().apply {
                    timeInMillis=now
                    set(java.util.Calendar.HOUR_OF_DAY,0);set(java.util.Calendar.MINUTE,0)
                    set(java.util.Calendar.SECOND,0);set(java.util.Calendar.MILLISECOND,0)
                }.timeInMillis
                2 -> now-30L*24L*60L*60L*1000L
                3 -> now-365L*24L*60L*60L*1000L
                else -> null
            }
            if(start!=null) { where.add("created_at>=?");args.add(start.toString()) }
            val selectedType=typeFilter.selectedItem.toString()
            if(selectedType!="همه عملیات") { where.add("kind=?");args.add(selectedType) }
            val selectedAccount=accountFilter.selectedItem.toString()
            if(selectedAccount!="همه حساب‌ها") {
                where.add("(source=? OR destination=?)")
                args.add(selectedAccount);args.add(selectedAccount)
            }
            val personName=personFilter.text.toString().trim()
            if(personName.isNotBlank()) { where.add("person LIKE ?");args.add("%$personName%") }
            val sqlWhere=where.joinToString(" AND ")
            var income=0L
            var expense=0L
            var transfers=0L
            var other=0L
            var count=0
            val lines=mutableListOf<String>()
            db.readableDatabase.rawQuery(
                "SELECT kind,amount,source,destination,person,note,created_at FROM entries WHERE $sqlWhere ORDER BY created_at DESC,id DESC LIMIT 300",
                args.toTypedArray()
            ).use { c ->
                while(c.moveToNext()) {
                    val k=c.getString(0)
                    val amountValue=c.getLong(1)
                    val src=c.getString(2).orEmpty()
                    val dst=c.getString(3).orEmpty()
                    val who=c.getString(4).orEmpty()
                    val memo=c.getString(5).orEmpty()
                    val date=c.getLong(6)
                    count++
                    when(k) {
                        "درآمد" -> income+=amountValue
                        "هزینه" -> expense+=amountValue
                        "انتقال" -> transfers+=amountValue
                        else -> other+=amountValue
                    }
                    val details=listOf(
                        if(src.isNotBlank()) "مبدأ: $src" else "",
                        if(dst.isNotBlank()) "مقصد: $dst" else "",
                        if(who.isNotBlank()) "طرف حساب: $who" else "",
                        if(memo.isNotBlank()) memo else ""
                    ).filter { it.isNotBlank() }.joinToString(" | ")
                    lines.add("$count) $k  •  \${NumberFormat.getNumberInstance(Locale("fa","IR")).format(amountValue)} تومان\n   \${jalaliDate(date)}\n   $details")
                }
            }
            val fmt=NumberFormat.getNumberInstance(Locale("fa","IR"))
            summaryText.text=
                "تعداد تراکنش‌ها: \${fmt.format(count)}\n"+
                "مجموع درآمد: \${fmt.format(income)} تومان\n"+
                "مجموع هزینه: \${fmt.format(expense)} تومان\n"+
                "مجموع انتقال: \${fmt.format(transfers)} تومان\n"+
                "سایر عملیات مالی: \${fmt.format(other)} تومان\n"+
                "مانده کل حساب‌ها: \${fmt.format(db.balance())} تومان"
            listText.text=if(lines.isEmpty()) "تراکنشی مطابق فیلترهای انتخاب‌شده پیدا نشد."
                else lines.joinToString("\n\n")
        }
        root.addView(button("نمایش گزارش") { refreshReport() })
        period.onItemSelectedListener=object:android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent:android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent:android.widget.AdapterView<*>?,view:View?,position:Int,id:Long) { refreshReport() }
        }
        typeFilter.onItemSelectedListener=object:android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent:android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent:android.widget.AdapterView<*>?,view:View?,position:Int,id:Long) { refreshReport() }
        }
        accountFilter.onItemSelectedListener=object:android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent:android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent:android.widget.AdapterView<*>?,view:View?,position:Int,id:Long) { refreshReport() }
        }
        personFilter.setOnEditorActionListener { _,_,_ -> refreshReport();false }
        setContentView(scroll)
        refreshReport()
    }

    private fun normalized(s:String):String {
        val map=mapOf('۰' to '0','۱' to '1','۲' to '2','۳' to '3','۴' to '4','۵' to '5','۶' to '6','۷' to '7','۸' to '8','۹' to '9','٠' to '0','١' to '1','٢' to '2','٣' to '3','٤' to '4','٥' to '5','٦' to '6','٧' to '7','٨' to '8','٩' to '9')
        return s.map { map[it] ?: it }.joinToString("").replace(",","").replace("٬","")
    }
    private fun cleanFa(s:String):String =
        s.replace('ي','ی').replace('ك','ک').replace('ۀ','ه').replace('ة','ه')
            .replace('‌',' ').replace('ـ',' ').replace(Regex("[،؛,.!?؟]")," ")
            .replace(Regex("\\s+")," ").trim()

    private fun parsePersianAmount(text:String):Long? {
        val t=cleanFa(normalized(text))
        val words=mapOf(
            "صفر" to 0L,"یک" to 1L,"يه" to 1L,"دو" to 2L,"سه" to 3L,"چهار" to 4L,"پنج" to 5L,
            "شش" to 6L,"شیش" to 6L,"هفت" to 7L,"هشت" to 8L,"نه" to 9L,"ده" to 10L,
            "یازده" to 11L,"دوازده" to 12L,"سیزده" to 13L,"چهارده" to 14L,"پانزده" to 15L,
            "شانزده" to 16L,"هفده" to 17L,"هجده" to 18L,"نوزده" to 19L,
            "بیست" to 20L,"سی" to 30L,"چهل" to 40L,"پنجاه" to 50L,"شصت" to 60L,
            "هفتاد" to 70L,"هشتاد" to 80L,"نود" to 90L,
            "صد" to 100L,"یکصد" to 100L,"دویست" to 200L,"سیصد" to 300L,
            "چهارصد" to 400L,"پانصد" to 500L,"ششصد" to 600L,"هفتصد" to 700L,
            "هشتصد" to 800L,"نهصد" to 900L
        )
        var total=0L
        var group=0L
        var active=false
        var found=false
        for(token in t.split(" ")) {
            val digits=token.replace(",","").replace("٬","").toLongOrNull()
            when {
                digits!=null -> { group+=digits; active=true; found=true }
                words.containsKey(token) -> { group+=words[token]!!; active=true; found=true }
                token=="هزار" -> { total+=maxOf(1L,group)*1000L; group=0; active=true; found=true }
                token=="میلیون" || token=="میلیونی" -> { total+=maxOf(1L,group)*1000000L; group=0; active=true; found=true }
                token=="میلیارد" -> { total+=maxOf(1L,group)*1000000000L; group=0; active=true; found=true }
                active -> break
            }
        }
        if(!found) return null
        val value=total+group
        return if(value>0L) value else null
    }

    private fun parseCommand() {
        val raw=command.text.toString().trim()
        if(raw.isBlank()) { command.error="ابتدا فرمان را تایپ یا ضبط کنید"; return }
        val text=cleanFa(raw)
        val amountValue=parsePersianAmount(text)
        if(amountValue!=null) amount.setText(amountValue.toString())

        val isTransfer=text.contains("انتقال") || (text.contains("از حساب") && text.contains("به حساب"))
        val isOpening=(text.contains("ایجاد") || text.contains("افتتاح") || text.contains("بساز")) &&
            (text.contains("بانک") || text.contains("حساب")) && (text.contains("موجودی اولیه") || text.contains("با موجودی"))
        val isCreditPurchase=(text.contains("خرید") || text.contains("خریدم")) &&
            (text.contains("نسیه") || text.contains("بصورت نسیه") || text.contains("به صورت نسیه"))
        val selected=when {
            isOpening -> "افتتاح حساب"
            isTransfer -> "انتقال"
            isCreditPurchase -> "خرید نسیه"
            text.contains("قرض گرفتم") || text.contains("وام گرفتم") -> "قرض دریافتی"
            text.contains("قرض دادم") || text.contains("وام دادم") -> "قرض پرداختی"
            text.contains("خرید") || text.contains("پرداخت") || text.contains("برداشت") || text.contains("هزینه") -> "هزینه"
            text.contains("واریز") || text.contains("حقوق") || text.contains("درآمد") || text.contains("دریافت") -> "درآمد"
            else -> null
        }
        val choices=listOf("درآمد","هزینه","انتقال","قرض پرداختی","قرض دریافتی","تسویه بدهی","دریافت طلب","افتتاح حساب","خرید نسیه")
        if(selected!=null) kind.setSelection(choices.indexOf(selected))

        if(isOpening) {
            val name=Regex("(?:ایجاد|افتتاح|بساز)\\s*(?:بانک|حساب)?\\s*(.+?)\\s+با\\s+موجودی").find(text)?.groupValues?.get(1)?.trim()
                ?: Regex("(?:بانک|حساب)\\s+(.+?)\\s+با\\s+موجودی").find(text)?.groupValues?.get(1)?.trim()
            if(!name.isNullOrBlank()) {
                destination.setText(name)
                source.setText("")
                person.setText("")
                note.setText("افتتاح حساب $name")
            }
        } else if(isTransfer) {
            val from=Regex("از\\s+(?:حساب\\s+)?(.+?)\\s+به\\s+(?:حساب\\s+)?").find(text)?.groupValues?.get(1)?.trim()
            val to=Regex("به\\s+(?:حساب\\s+)?(.+?)(?:\\s+مبلغ|$)").find(text)?.groupValues?.get(1)?.trim()
            if(!from.isNullOrBlank()) source.setText(from)
            if(!to.isNullOrBlank()) destination.setText(to)
            person.setText("")
            note.setText("انتقال بین حساب‌ها")
        } else if(selected=="درآمد") {
            val to=Regex("به\\s+حساب\\s+(.+?)(?:\\s+مبلغ|$)").find(text)?.groupValues?.get(1)?.trim()
                ?: Regex("حساب\\s+(.+?)\\s+مبلغ").find(text)?.groupValues?.get(1)?.trim()
            if(!to.isNullOrBlank()) destination.setText(to)
            source.setText("")
            note.setText(if(text.contains("حقوق")) "حقوق" else "واریزی")
        } else {
            val fromAccount=Regex("(?:پرداخت از|از بانک|از حساب)\\s+(.+?)(?:\\s+بابت|\\s+و\\s+پرداخت|$)").find(text)?.groupValues?.get(1)?.trim()
            if(!fromAccount.isNullOrBlank()) source.setText(fromAccount.removePrefix("حساب ").trim())
            val payee=if(text.contains("خرید")) {
                Regex("از\\s+(.+?)(?:\\s+و\\s+پرداخت|\\s+بصورت|\\s+به صورت|$)").find(text)?.groupValues?.get(1)?.trim()
            } else {
                Regex("به\\s+(.+?)(?:\\s+بابت|\\s+برای|$)").find(text)?.groupValues?.get(1)?.trim()
            }
            if(!payee.isNullOrBlank() && !payee.startsWith("حساب ")) person.setText(payee)
            val item=when {
                text.contains("بابت") -> text.substringAfter("بابت").trim()
                text.contains("خرید") -> Regex("تومان\\s+(.+?)\\s+از\\s+").find(text)?.groupValues?.get(1)?.trim().orEmpty()
                else -> ""
            }
            if(item.isNotBlank()) note.setText(item)
            else if(isCreditPurchase) note.setText("خرید نسیه")
        }

        db.accounts().forEach { account ->
            if(text.contains(cleanFa(account))) {
                when {
                    isTransfer -> {
                        if(source.text.isBlank()) source.setText(account)
                        else if(destination.text.isBlank()) destination.setText(account)
                    }
                    selected=="درآمد" -> destination.setText(account)
                    selected=="هزینه" && source.text.isBlank() -> source.setText(account)
                }
            }
        }
        if(this::parsedPanel.isInitialized) parsedPanel.visibility=View.VISIBLE
        Toast.makeText(this,"فرمان تجزیه شد؛ اطلاعات را بررسی و ویرایش کنید.",Toast.LENGTH_LONG).show()
    }
    private fun saveEntry() {
        val n=normalized(amount.text.toString()).toLongOrNull()
        if(n==null || n<=0) { amount.error="مبلغ معتبر به تومان وارد کنید"; return }
        val k=kind.selectedItem.toString()
        if(k=="افتتاح حساب") {
            val newName=destination.text.toString().trim()
            if(newName.isBlank()) { destination.error="نام بانک یا حساب را وارد کنید"; return }
            if(db.hasAccount(newName)) { destination.error="این حساب از قبل ثبت شده است"; return }
        }
        if((k=="هزینه" || k=="انتقال" || k=="قرض پرداختی" || k=="تسویه بدهی") && source.text.isBlank()) { source.error="حساب مبدأ را مشخص کنید"; return }
        if(k=="انتقال" && destination.text.isBlank()) { destination.error="حساب مقصد را مشخص کنید"; return }
        if(k in listOf("درآمد","قرض دریافتی","دریافت طلب") && destination.text.isBlank()) { destination.error="حساب مقصد را مشخص کنید"; return }
        if(k in listOf("خرید نسیه","قرض پرداختی","قرض دریافتی","تسویه بدهی","دریافت طلب") && person.text.isBlank()) { person.error="نام شخص یا فروشگاه را مشخص کنید"; return }
        try { db.addEntry(k,n,source.text.toString().trim(),destination.text.toString().trim(),person.text.toString().trim(),note.text.toString().trim()) }
        catch(e:Exception) { Toast.makeText(this,e.message ?: "ثبت تراکنش انجام نشد.",Toast.LENGTH_LONG).show(); return }
        Toast.makeText(this,"تراکنش ثبت شد.",Toast.LENGTH_SHORT).show()
        if(this::command.isInitialized) command.text.clear()
        amount.text.clear(); source.text.clear(); destination.text.clear(); person.text.clear(); note.text.clear()
        showHome()
    }
    private fun refresh() {
        val f=NumberFormat.getNumberInstance(Locale("fa","IR"))
        val bank=db.balance()
        var debt=0L
        var credit=0L
        db.readableDatabase.rawQuery("SELECT COALESCE(SUM(CASE WHEN balance>0 THEN balance ELSE 0 END),0), COALESCE(SUM(CASE WHEN balance<0 THEN -balance ELSE 0 END),0) FROM people",null).use { c ->
            if(c.moveToFirst()) { debt=c.getLong(0); credit=c.getLong(1) }
        }
        netValue.text="${f.format(bank+credit-debt)} تومان"
        bankValue.text="${f.format(bank)} تومان"
        debtValue.text="${f.format(debt)} تومان"
        creditValue.text="${f.format(credit)} تومان"
        recent.text=db.recent().joinToString("\n").ifBlank { "هنوز تراکنشی ثبت نشده است." }
    }}
