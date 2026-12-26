package com.bilingify.readest

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant

/** A write-only, user-selected Obsidian vault namespace. Never touches other notes. */
internal class LearningVault(private val context: Context, private val source: String, private val folder: String) {
    private val prefs = context.getSharedPreferences("learning_vault_v1", Context.MODE_PRIVATE)
    private val resolver = context.contentResolver
    fun uri(): Uri? = prefs.getString("tree", null)?.let(Uri::parse)?.takeIf { uri ->
        resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission && it.isWritePermission }
    }
    fun picker() = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
    fun connect(data: Intent) {
        val uri = requireNotNull(data.data)
        val flags = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        require(flags == (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
        resolver.takePersistableUriPermission(uri, flags)
        prefs.edit().putString("tree", uri.toString()).apply()
    }
    fun disconnect() {
        uri()?.let { runCatching { resolver.releasePersistableUriPermission(it,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } }
        prefs.edit().remove("tree").remove("last_status").apply()
    }
    fun status() = if (uri()==null) "Choose the same Obsidian vault in each Hub" else
        prefs.getString("last_status", "Connected · waiting for data") ?: "Connected"
    private fun child(tree: Uri, parent: Uri, name: String): Uri? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent))
        resolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            while(c.moveToNext()) if(c.getString(1)==name)
                return DocumentsContract.buildDocumentUriUsingTree(tree,c.getString(0))
        }
        return null
    }
    private fun dir(tree: Uri, parent: Uri, name: String): Uri =
        child(tree,parent,name) ?: requireNotNull(DocumentsContract.createDocument(resolver,parent,
            DocumentsContract.Document.MIME_TYPE_DIR,name))
    private fun read(uri: Uri): ByteArray = requireNotNull(resolver.openInputStream(uri)).use {
        val bytes = it.readNBytesCompat(1_048_577)
        require(bytes.size <= 1_048_576) { "Existing generated file exceeds safe size" }
        bytes
    }
    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out=java.io.ByteArrayOutputStream(); val buf=ByteArray(8192)
        while(out.size()<limit) { val n=read(buf,0,minOf(buf.size,limit-out.size())); if(n<0)break; if(n>0)out.write(buf,0,n) }
        return out.toByteArray()
    }
    private fun write(tree: Uri, parent: Uri, name: String, mime: String, value: String) {
        val bytes=value.toByteArray(Charsets.UTF_8); require(bytes.size<=1_048_576)
        val expected=digest(value)
        val key="hash:${tree}:${folder}:${name}"
        val old=child(tree,parent,name)
        if(old!=null) {
            val current=read(old).toString(Charsets.UTF_8)
            val actual=digest(current)
            if(actual==expected){prefs.edit().putString(key,expected).apply();return}
            require(prefs.getString(key,null)==actual) { "A generated file was edited: $name. Move it elsewhere before syncing." }
        }
        val destination=old ?: requireNotNull(DocumentsContract.createDocument(resolver,parent,mime,name))
        requireNotNull(resolver.openOutputStream(destination,"wt")).use { it.write(bytes) }
        prefs.edit().putString(key,expected).apply()
    }
    @Synchronized fun publish(records: JSONArray, total: Int=records.length()) {
        val tree=uri() ?: return
        try {
            val root=DocumentsContract.buildDocumentUriUsingTree(tree,DocumentsContract.getTreeDocumentId(tree))
            val base=dir(tree,dir(tree,root,"_LifeHub"),folder)
            val index=StringBuilder("# $folder\n\nGenerated learning index. Edit your own notes outside this folder.\n\n")
            for(i in 0 until minOf(records.length(),250)) {
                val r=records.getJSONObject(i)
                val id=r.getString("id"); require(id.matches(Regex("[a-zA-Z0-9_-]{1,80}")))
                val title=plain(r.optString("title")).take(200)
                val name="record-$id"
                val detail=StringBuilder("---\nlifehub_source: $source\nlifehub_id: $id\ntags: [lifehub, intellectual]\n---\n\n# $title\n\n[[_LifeHub/$folder/Index|$folder]]\n\n")
                for(k in listOf("kind","author","status","progress","durationMinutes","positionMinutes","updatedAt","dueDate","url","notes","minutes","skill")) {
                    if(r.has(k)&&!r.isNull(k)) detail.append("- ").append(k).append(": ").append(plain(r.optString(k)).take(2500)).append('\n')
                }
                write(tree,base,"$name.md","text/markdown",detail.toString())
                index.append("- [[_LifeHub/$folder/$name|").append(title.replace("|"," ").replace("[","(").replace("]",")")).append("]]")
                if(r.has("progress")&&!r.isNull("progress"))index.append(" · ").append(r.optInt("progress")).append("%")
                index.append('\n')
            }
            if(total>records.length())index.append("\nShowing ").append(records.length()).append(" of ").append(total).append(" records.\n")
            write(tree,base,"Index.md","text/markdown",index.toString())
            // Don't rewrite an unchanged snapshot every 30 seconds; retain the actual data timestamp.
            val old=child(tree,base,"learning-v1.json")
            val previous=old?.let { runCatching { JSONObject(read(it).toString(Charsets.UTF_8)) }.getOrNull() }
            val signature=digest(records.toString()+"|"+total)
            val generated=if(previous?.optString("signature")==signature) previous.optString("generatedAt") else Instant.now().toString()
            val envelope=JSONObject().put("format","LifeHub.learning").put("version",1).put("source",source)
                .put("generatedAt",generated).put("signature",signature).put("total",total).put("records",records)
            write(tree,base,"learning-v1.json","application/json",envelope.toString())
            prefs.edit().putString("last_status","Synced ${records.length()} records · ${Instant.now()}").apply()
        } catch(e: Exception) {
            prefs.edit().putString("last_status","Sync failed: ${e.message?.take(160) ?: "check vault permission"}").apply()
            throw e
        }
    }
    companion object {
        fun digest(value: String): String=MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        private fun plain(value:String)=value.replace('\r',' ').replace('\n',' ').replace("<","‹").replace(">","›")
    }
}
