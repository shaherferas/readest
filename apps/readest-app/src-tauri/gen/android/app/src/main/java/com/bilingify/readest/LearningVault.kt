package com.bilingify.readest

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant

internal class LearningVault(context: Context, private val source: String, private val folder: String) {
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
        prefs.edit().putString("tree", uri.toString()).remove("last_status").apply()
    }
    fun disconnect() {
        uri()?.let { runCatching { resolver.releasePersistableUriPermission(it,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } }
        prefs.edit().remove("tree").remove("last_status").apply()
    }
    fun status() = if (uri()==null) "Choose the same Obsidian vault in each Hub" else
        prefs.getString("last_status", "Connected · waiting for data") ?: "Connected"
    fun setStatus(message: String) { prefs.edit().putString("last_status",message.take(300)).apply() }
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
    private fun read(uri: Uri): String = requireNotNull(resolver.openInputStream(uri)).use {
        val out=java.io.ByteArrayOutputStream(); val buf=ByteArray(8192)
        while(true){val n=it.read(buf);if(n<0)break;if(n>0)out.write(buf,0,n);require(out.size()<=8_388_608){"Generated file exceeds 8 MB"}}
        out.toString("UTF-8")
    }
    private fun root(tree:Uri)=DocumentsContract.buildDocumentUriUsingTree(tree,DocumentsContract.getTreeDocumentId(tree))
    private fun projects(tree:Uri):JSONObject? = runCatching {
        val hub=child(tree,root(tree),"_LifeHub")?:return@runCatching null
        val life=child(tree,hub,"LifeHub")?:return@runCatching null
        val file=child(tree,life,"projects-v1.json")?:return@runCatching null
        JSONObject(read(file)).takeIf{it.optString("format")=="LifeHub.projects"&&it.optInt("version")==1}
    }.getOrNull()
    fun projectSignature():String = uri()?.let{tree->projects(tree)?.let{digest(it.toString())}} ?: ""
    private fun projectLinks(catalog:JSONObject?,id:String):List<Pair<String,String>>{
        val rows=catalog?.optJSONArray("projects")?:return emptyList()
        return (0 until minOf(rows.length(),4000)).mapNotNull{ i->
            val p=rows.optJSONObject(i)?:return@mapNotNull null
            val refs=p.optJSONArray("learningRefs")?:return@mapNotNull null
            if((0 until refs.length()).none{refs.optString(it)=="$source:$id"})return@mapNotNull null
            val path=p.optString("notePath")
            if(!path.startsWith("_LifeHub/LifeHub/Projects/")||path.contains("..")||path.any{it in "[]|#\\\r\n"})return@mapNotNull null
            path to p.optString("title","Project")
        }
    }
    @Synchronized fun publish(records: JSONArray, total: Int=records.length()) {
        val tree=uri() ?: return
        try {
            val hub=dir(tree,root(tree),"_LifeHub")
            val base=dir(tree,hub,folder)
            val catalog=projects(tree)
            val manifestKey="owned:$tree:$folder"
            val old=runCatching{JSONObject(prefs.getString(manifestKey,"{}")?:"{}")}.getOrDefault(JSONObject())
            // compat: track old flat generated files so migration does not remove edited notes.
            for((key,value) in prefs.all){
                val prefix="hash:$tree:$folder:"
                if(key.startsWith(prefix)&&value is String)old.put(key.removePrefix(prefix),value)
            }
            val next=JSONObject()
            val directories=mutableMapOf<String,Uri>()
            fun parent(path:String):Uri = if(!path.contains('/'))base else directories.getOrPut(path.substringBefore('/')){dir(tree,base,path.substringBefore('/'))}
            var conflicts=0
            fun write(path:String,mime:String,value:String){
                require(uri()==tree){"Vault permission changed"}
                val bytes=value.toByteArray(Charsets.UTF_8);require(bytes.size<=8_388_608)
                val hash=digest(value);val p=parent(path);val name=path.substringAfterLast('/')
                val existing=child(tree,p,name)
                if(existing!=null){
                    val present=digest(read(existing))
                    if(present==hash){next.put(path,hash);return}
                    if(old.optString(path)!=present){conflicts++;return}
                }
                val file=existing?:requireNotNull(DocumentsContract.createDocument(resolver,p,mime,name))
                requireNotNull(resolver.openOutputStream(file,"wt")).use{it.write(bytes)}
                next.put(path,hash);old.put(path,hash)
                prefs.edit().putString(manifestKey,old.toString()).apply()
            }
            val index=StringBuilder("# $folder\n\n")
            if(catalog!=null)index.append("- [[_LifeHub/LifeHub/LifeHub Index|LifeHub]]\n")
            val grouped=linkedMapOf<String,MutableList<String>>()
            val normalized=JSONArray()
            val ids=mutableSetOf<String>()
            for(i in 0 until minOf(records.length(),2000)){
                val raw=records.optJSONObject(i)?:continue
                val id=raw.optString("id")
                if(!id.matches(Regex("[a-zA-Z0-9_-]{1,80}"))||!ids.add(id))continue
                val r=JSONObject(raw.toString())
                val title=plain(r.optString("title","Untitled")).take(200).ifBlank{"Untitled"}
                val kind=r.optString("kind")
                val category=when(kind){"audiobook"->"Audiobooks";"book"->"Books";"course"->"Courses";"flashcard"->"Flashcards";"skill"->"Skills";"study"->"Study sessions";else->"Other"}
                val filename=safe(title)+" — "+digest(id).take(10)
                val relative="$category/$filename.md"
                val path="_LifeHub/$folder/$category/$filename"
                r.put("notePath",path)
                normalized.put(r)
                val detail=StringBuilder("---\nlifehub_id: "+JSONObject.quote(id)+"\nsource: $source\nkind: "+JSONObject.quote(kind)+"\naliases: ["+JSONObject.quote(title)+"]\ntags: [lifehub, intellectual]\n")
                for(k in listOf("author","status","progress","durationMinutes","positionMinutes","updatedAt","createdAt","dueDate","url","minutes","format")){
                    if(r.has(k)&&!r.isNull(k))detail.append(k).append(": ").append(if(r.opt(k) is Number)r.opt(k).toString() else JSONObject.quote(r.optString(k))).append('\n')
                }
                detail.append("---\n\n# ").append(title).append("\n\n")
                if(r.optString("notes").isNotBlank())detail.append("## Notes\n\n").append(r.optString("notes").take(2500)).append("\n\n")
                if(r.has("progress")&&!r.isNull("progress"))detail.append("Progress: ").append(r.optInt("progress")).append("%\n\n")
                detail.append("## Connections\n\n- [[_LifeHub/$folder/Index|$folder]]\n")
                if(catalog!=null)detail.append("- [[_LifeHub/LifeHub/Dimensions/Intellectual|Intellectual wellness]]\n")
                for((projectPath,projectTitle) in projectLinks(catalog,id))detail.append("- Project: [[$projectPath|").append(label(projectTitle)).append("]]\n")
                write(relative,"text/markdown",detail.toString())
                grouped.getOrPut(category){mutableListOf()}.add("- [[$path|"+label(title)+"]]")
            }
            for((category,links) in grouped){
                index.append("## $category (").append(links.size).append(")\n\n").append(links.joinToString("\n")).append("\n\n")
            }
            if(total>normalized.length())index.append("Showing ").append(normalized.length()).append(" of ").append(total).append(" records.\n")
            write("Index.md","text/markdown",index.toString())
            val signature=digest(normalized.toString()+"|"+total)
            val existing=child(tree,base,"learning-v1.json")
            val previous=existing?.let{runCatching{JSONObject(read(it))}.getOrNull()}
            val generated=if(previous?.optString("signature")==signature)previous.optString("generatedAt")else Instant.now().toString()
            val envelope=JSONObject().put("format","LifeHub.learning").put("version",1).put("source",source)
                .put("generatedAt",generated).put("signature",signature).put("total",total).put("records",normalized)
            write("learning-v1.json","application/json",envelope.toString())
            // guard: remove only unchanged files that this app generated in this vault.
            for(path in old.keys().asSequence().toList()){
                if(next.has(path)||path=="learning-v1.json"||path=="Index.md")continue
                if(path.split('/').size !in 1..2||path.contains("..")||!path.endsWith(".md"))continue
                val p=parent(path);val existingFile=child(tree,p,path.substringAfterLast('/'))?:continue
                if(digest(read(existingFile))==old.optString(path)&&uri()==tree){
                    if(!DocumentsContract.deleteDocument(resolver,existingFile))next.put(path,old.optString(path))
                }else{conflicts++;next.put(path,old.optString(path))}
            }
            val edit=prefs.edit().putString(manifestKey,next.toString())
            for(key in prefs.all.keys.filter{it.startsWith("hash:$tree:$folder:")})edit.remove(key)
            edit.apply()
            val limit=if(total>normalized.length())" of $total" else ""
            setStatus("Synced ${normalized.length()}$limit records · ${grouped.size} categories" + (if (conflicts > 0) " · $conflicts edited files left unchanged" else ""))
        } catch(e: Exception) {
            setStatus("Sync failed: "+(e.message?.take(160) ?: "check vault permission"))
            throw e
        }
    }
    companion object {
        fun digest(value: String): String=MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        private fun plain(value:String)=value.replace('\r',' ').replace('\n',' ').replace("<","‹").replace(">","›")
        private fun label(value:String)=plain(value).replace('[','(').replace(']',')').replace('|',' ')
        private fun safe(value:String)=value.map{if(it.code<32||it in "<>:\\\"/|?*#^[]%")' ' else it}.joinToString("").replace(Regex("\\s+")," ").trim().trim('.').take(52).ifBlank{"Untitled"}
    }
}
