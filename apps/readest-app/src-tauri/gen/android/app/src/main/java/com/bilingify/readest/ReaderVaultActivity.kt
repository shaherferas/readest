package com.bilingify.readest

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.graphics.Color
import android.widget.*
import android.view.Gravity
import org.json.JSONObject
import org.json.JSONArray
import java.time.Instant
import java.io.File
import java.util.concurrent.Executors

/** Separate local settings entry; the Readest reader and library remain unchanged. */
class ReaderVaultActivity: Activity() {
    private val vault by lazy { LearningVault(this,"readerhub","ReaderHub") }
    private lateinit var status: TextView
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        val dp={n:Int -> (n*resources.displayMetrics.density).toInt()}
        val layout=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(dp(24),dp(32),dp(24),dp(20));setBackgroundColor(Color.rgb(238,244,246)) }
        fun label(s:String,size:Int)=TextView(this).apply{text=s;textSize=size.toFloat();setTextColor(Color.rgb(23,43,59));setPadding(0,dp(8),0,dp(12))}
        layout.addView(label("ReaderHub Connect",28))
        layout.addView(label("Connect your reading library to LifeHub and Obsidian. Select the same vault root as the other Hub apps.",16))
        status=label(vault.status(),15);layout.addView(status)
        fun button(name:String,click:()->Unit){layout.addView(Button(this).apply{text=name;isAllCaps=false;setOnClickListener{click()}})}
        button("Choose Obsidian vault"){startActivityForResult(vault.picker(),9302)}
        button("Sync reading progress now"){sync()}
        button("Open ReaderHub"){startActivity(Intent(this,MainActivity::class.java))}
        button("Open LifeHub learning & projects"){
            runCatching{startActivity(Intent().setClassName("com.shaherferas.lifehub","com.shaherferas.lifehub.MainActivity").putExtra("lifehub_learning_open",true))}
                .onFailure{status.text="Install LifeHub first"}
        }
        button("Disconnect vault"){vault.disconnect();status.text=vault.status()}
        layout.addView(label("Only book titles, authors, formats and progress are exported. No book contents, files or account credentials are copied.",14))
        setContentView(ScrollView(this).apply{addView(layout)})
    }
    override fun onResume(){super.onResume();if(::status.isInitialized)sync()}
    private fun sync(){ReaderLearningSync.publish(applicationContext){message->runOnUiThread{if(!isFinishing)status.text=message}}}
    @Deprecated("Android activity result")
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?){
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode==9302&&resultCode==RESULT_OK&&data!=null){runCatching{vault.connect(data)}.onSuccess{sync()}.onFailure{status.text="Unable to grant vault access"}}
    }
}
internal object ReaderLearningSync{
    private val executor=Executors.newSingleThreadExecutor()
    private var lastSignature:String?=null
    private fun checkpoint(c:Context):JSONObject {
        val snapshots=listOf(File(c.cacheDir,"readerhub-learning.json"),File(c.filesDir,"readerhub-learning.json"),File(c.filesDir,"Readest/readerhub-learning.json"))
            .filter{it.isFile&&it.length()<=8_388_608}.sortedByDescending{it.lastModified()}
        for(file in snapshots){
            val value=runCatching{JSONObject(file.readText())}.getOrNull()
            if(value?.optInt("version")==1&&value.optJSONArray("records")!=null)return value
        }
        // The default library is a private file owned by Readest. Use metadata only.
        // This recovers existing libraries even if the WebView checkpoint failed.
        val file=File(c.filesDir,"Readest/Books/library.json")
        require(file.isFile&&file.length()<=16_777_216){"Open the ReaderHub library first, then return to sync."}
        val library=JSONArray(file.readText())
        val live=(0 until library.length()).mapNotNull{library.optJSONObject(it)}
            .filter{it.optLong("deletedAt",0)<=0&&it.optString("hash").matches(Regex("[a-zA-Z0-9_-]{1,80}"))}
            .sortedByDescending{it.optLong("updatedAt",it.optLong("lastUpdated",0))}
        val records=JSONArray()
        for(book in live.take(2000)){
            val progress=book.optJSONArray("progress")
            val total=progress?.optDouble(1,0.0)?:0.0
            val read=progress?.optDouble(0,0.0)?:0.0
            val status=book.optString("readingStatus")
            val percent=if(status=="finished")100 else if(total>0&&read.isFinite()&&total.isFinite())(100*read/total).toInt().coerceIn(0,100) else null
            val updated=book.optLong("updatedAt",book.optLong("lastUpdated",0))
            records.put(JSONObject().put("id",book.optString("hash")).put("kind","book")
                .put("title",book.optString("title","Untitled").take(200)).put("author",book.optString("author").take(200))
                .put("status",status.ifBlank{if((percent?:0)>0)"reading" else "unread"})
                .put("progress",percent?:JSONObject.NULL).put("format",book.optString("format"))
                .put("updatedAt",runCatching{Instant.ofEpochMilli(updated).toString()}.getOrDefault("")))
        }
        return JSONObject().put("version",1).put("total",live.size).put("records",records)
    }
    fun publish(context:Context, callback:((String)->Unit)?=null) {
        val c=context.applicationContext
        executor.execute {
            val vault=LearningVault(c,"readerhub","ReaderHub")
            if(vault.uri()==null){callback?.invoke(vault.status());return@execute}
            try{
                val json=checkpoint(c)
                require(json.optInt("version")==1)
                val records=json.getJSONArray("records")
                require(records.length()<=2000)
                val signature=LearningVault.digest(records.toString()+"|"+json.optInt("total")+"|"+vault.uri()+"|"+vault.projectSignature())
                if(signature!=lastSignature||callback!=null){
                    vault.publish(records,json.optInt("total",records.length()))
                    lastSignature=signature
                }
                callback?.invoke(vault.status())
            }catch(e:Exception){val message="Sync unavailable: ${e.message?.take(160) ?: "check vault access"}";vault.setStatus(message);callback?.invoke(message)}
        }
    }
}
