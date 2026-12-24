package com.aaronzandman.teamq

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

/**
 * Pulls the WHOLE Charlotte East team queue fresh from SAP (the ZPMFS_TECHNICIAN_SRV data feed the ZFIELDTECH
 * app already loads), so orphan calls and other work centers aren't missed, then shows it filtered to your
 * work centers / unassigned. You sign in to SAP once in the app; nothing leaves the phone except the SAP
 * requests themselves and whatever you choose to Share.
 */
class MainActivity : Activity() {

    private val green = Color.parseColor("#1F6B4F")
    private val red = Color.parseColor("#C0392B")
    private lateinit var web: WebView
    private lateinit var title: TextView
    private lateinit var recBtn: Button
    private var recording = false
    @Volatile private var lastRaw: String = ""
    @Volatile private var savedPath: String = "[]"
    private val SAP = "https://flpassociateapps.publix.com/sap/bc/ui2/flp#ZFIELDTECH-monitor"
    private fun prefs() = getSharedPreferences("teamq", Context.MODE_PRIVATE)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE) }

        savedPath = prefs().getString("path", "[]") ?: "[]"

        val bar = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(green); setPadding(dp(10), dp(8), dp(10), dp(8)) }
        title = TextView(this).apply { text = "Team Queue"; setTextColor(Color.WHITE); textSize = 15f }
        bar.addView(title)
        val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btns.addView(barBtn("SAP") { showSap() })
        recBtn = barBtn("● Record path") { toggleRecord() }
        btns.addView(recBtn)
        btns.addView(barBtn("Auto-open") { autoOpen() })
        btns.addView(barBtn("Pull") { pull() })
        bar.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(btns); setPadding(0, dp(6), 0, 0) })
        root.addView(bar)

        web = WebView(this)
        web.settings.apply { javaScriptEnabled = true; domStorageEnabled = true; databaseEnabled = true; javaScriptCanOpenWindowsAutomatically = true }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(v: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(v, url, favicon)
                if (url != null && url.startsWith("http")) v?.evaluateJavascript(INTERCEPTOR, null)
            }
        }
        web.addJavascriptInterface(Bridge(), "Cap")
        root.addView(web, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        showSap()
        Thread { try { Updater.check(this, 6 * 3600_000L) } catch (_: Exception) {} }.start()
    }

    override fun onBackPressed() { if (web.canGoBack()) web.goBack() else super.onBackPressed() }

    private fun showSap() { title.text = "Team Queue — sign in to SAP"; web.loadUrl(SAP) }
    private fun pull() {
        val u = web.url ?: ""
        if (!u.startsWith("http")) { toast("Open SAP and sign in first."); return }
        title.text = "Pulling the team queue…"
        web.evaluateJavascript(PULL, null)
    }
    private fun showResults() {
        title.text = "Team Queue — results"
        web.loadDataWithBaseURL("https://local.teamq/", RESULTS, "text/html", "utf-8", null)
    }

    // Record the taps you make walking to the team queue, so Auto-open can replay them next time.
    private fun toggleRecord() {
        val u = web.url ?: ""
        if (!u.startsWith("http")) { toast("Open SAP first, then record your walk to the team queue."); return }
        if (!recording) {
            recording = true
            recBtn.text = "■ Stop & save"; recBtn.setTextColor(red)
            web.evaluateJavascript("window.__TAPS=[];try{sessionStorage.setItem('capTAPS','[]')}catch(e){}", null)
            title.text = "Recording — tap through PTS Service Tech → Field Service → Team Queue"
        } else {
            recording = false
            recBtn.text = "● Record path"; recBtn.setTextColor(green)
            web.evaluateJavascript("Cap.savePath(JSON.stringify(window.__TAPS||[]))", null)
        }
    }
    private fun autoOpen() {
        val u = web.url ?: ""
        if (!u.startsWith("http")) { showSap(); toast("Signing in first — tap Auto-open again once the home page loads."); return }
        title.text = "Auto-opening the team queue…"
        web.evaluateJavascript(REPLAY, null)
    }

    inner class Bridge {
        @JavascriptInterface fun result(json: String) { lastRaw = json; runOnUiThread { showResults() } }
        @JavascriptInterface fun data(): String = lastRaw
        @JavascriptInterface fun openSap() = runOnUiThread { showSap() }
        @JavascriptInterface fun toast(msg: String) = runOnUiThread { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show() }
        @JavascriptInterface fun savePath(json: String) = runOnUiThread {
            savedPath = if (json.isBlank()) "[]" else json
            prefs().edit().putString("path", savedPath).apply()
            val n = Regex("\"text\"").findAll(savedPath).count()
            Toast.makeText(this@MainActivity, if (n > 0) "Saved $n steps. Tap Auto-open next time." else "No taps captured — try again.", Toast.LENGTH_LONG).show()
            title.text = "Team Queue"
        }
        @JavascriptInterface fun getPath(): String = savedPath
        @JavascriptInterface fun autoPull() = runOnUiThread { pull() }
        @JavascriptInterface fun getMap(): String = prefs().getString("wcTeam", "{}") ?: "{}"
        @JavascriptInterface fun saveMap(json: String) = runOnUiThread { if (json.isNotBlank() && json != "{}") prefs().edit().putString("wcTeam", json).apply() }
        @JavascriptInterface fun getMine(): String = prefs().getString("mine", "{}") ?: "{}"
        @JavascriptInterface fun saveMine(json: String) = runOnUiThread {
            prefs().edit().putString("mine", if (json.isBlank()) "{}" else json).apply()
            val n = Regex("\"CLT_|\"[A-Z]{3}_").findAll(json).count()
            Toast.makeText(this@MainActivity, if (n > 0) "Saved $n of your work centers." else "Cleared your work centers.", Toast.LENGTH_SHORT).show()
        }
        @JavascriptInterface fun copy(text: String) = runOnUiThread {
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Team Queue", text))
            Toast.makeText(this@MainActivity, "Copied.", Toast.LENGTH_SHORT).show()
        }
        @JavascriptInterface fun shareRaw() = runOnUiThread {
            try {
                val dir = File(filesDir, "exports").apply { mkdirs() }
                val cap = if (lastRaw.isBlank()) "null" else lastRaw
                val path = if (savedPath.isBlank()) "[]" else savedPath
                val f = File(dir, "team-queue-capture.json"); f.writeText("{\"capture\":$cap,\"path\":$path}")
                val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.files", f)
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/json")
                    .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share the raw capture"))
            } catch (e: Exception) { Toast.makeText(this@MainActivity, "Couldn't share: ${e.message}", Toast.LENGTH_LONG).show() }
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun barBtn(t: String, on: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 13f; setTextColor(green); setBackgroundColor(Color.WHITE)
        setPadding(dp(10), dp(4), dp(10), dp(4)); setOnClickListener { on() }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) }
    }
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    companion object {
        // On every SAP page: capture (1) the data-bearing OData bodies, (2) the FULL network timeline of
        // every request with method/status/timing, (3) navigation events, (4) your taps, and (5) a page-source
        // snapshot at each tap. All persisted to sessionStorage so they survive SPA reloads. This is the record
        // of exactly how you get to the team queue — the data to automate those steps and document the source.
        private const val INTERCEPTOR = """
(function(){
  var TOP=window;
  // The classic Fiori launchpad loads each app (Field Service, its Team Queue tab, the ServiceOrderSet call)
  // inside an IFRAME. So install the capture into the top window AND every same-origin iframe, now and as new
  // ones appear, all writing to ONE shared set of buffers on the top window.
  if(TOP.__capBoot){ try{ TOP.__capSweep&&TOP.__capSweep(); }catch(e){} return; }
  TOP.__capBoot=1;
  function ld(k,d){ try{ return JSON.parse(sessionStorage.getItem(k))||d; }catch(e){ return d; } }
  function sv(k,v,n){ try{ sessionStorage.setItem(k,JSON.stringify(v.slice(-n))); }catch(e){} }
  TOP.__CAP=ld('capCAP',[]); TOP.__NET=ld('capNET',[]); TOP.__TAPS=ld('capTAPS',[]); TOP.__SRC=ld('capSRC',[]);
  function keep(u){ return /odata|ZPMFS|ServiceOrder|TECHNICIAN/i.test(String(u||"")); }
  function net(r){ try{ r.t=Date.now(); TOP.__NET.push(r); if(TOP.__NET.length>500) TOP.__NET.shift(); sv('capNET',TOP.__NET,500); }catch(e){} }
  function addBody(u,s,b){ try{ TOP.__CAP.push({url:String(u),status:s,body:String(b||"").slice(0,400000)}); if(TOP.__CAP.length>60) TOP.__CAP.shift(); sv('capCAP',TOP.__CAP,60); }catch(e){} }
  function href(w){ try{ return w.location.href; }catch(e){ return "?"; } }
  function snap(win,doc,reason){ try{ var h=doc.documentElement.outerHTML||''; TOP.__SRC.push({t:Date.now(),reason:reason,url:href(win),title:doc.title,html:h.slice(0,150000)}); if(TOP.__SRC.length>10) TOP.__SRC.shift(); sv('capSRC',TOP.__SRC,10); }catch(e){} }
  function install(win,doc){
    try{ if(!win||!doc||win.__capIn) return; win.__capIn=1; }catch(e){ return; } // cross-origin access throws -> skip
    function rq(m,b){ return (m&&m!=='GET'&&typeof b==='string')?b.slice(0,8000):undefined; }
    try{ var of=win.fetch; if(of) win.fetch=function(){ var u=(arguments[0]&&arguments[0].url)||arguments[0]; var m=(arguments[1]&&arguments[1].method)||(arguments[0]&&arguments[0].method)||'GET'; var rb=arguments[1]&&arguments[1].body; var t0=Date.now();
      return of.apply(this,arguments).then(function(r){ net({frame:href(win),type:'fetch',method:m,url:String(u),status:r.status,ms:Date.now()-t0,req:rq(m,rb)}); if(keep(u)){ r.clone().text().then(function(t){ addBody(u,r.status,t); }).catch(function(){}); } return r; },
        function(e){ net({frame:href(win),type:'fetch',method:m,url:String(u),error:String(e),ms:Date.now()-t0,req:rq(m,rb)}); throw e; }); }; }catch(e){}
    try{ var XP=win.XMLHttpRequest&&win.XMLHttpRequest.prototype; if(XP&&!XP.__capX){ XP.__capX=1; var ox=XP.open, os=XP.send;
      XP.open=function(m,u){ this.__u=u; this.__m=m; return ox.apply(this,arguments); };
      XP.send=function(){ var x=this,t0=Date.now(),rb=arguments[0];
        x.addEventListener('load',function(){ net({frame:href(win),type:'xhr',method:x.__m,url:String(x.__u),status:x.status,ms:Date.now()-t0,req:rq(x.__m,rb)}); if(keep(x.__u)) addBody(x.__u,x.status,x.responseText); });
        x.addEventListener('error',function(){ net({frame:href(win),type:'xhr',method:x.__m,url:String(x.__u),error:'error',ms:Date.now()-t0,req:rq(x.__m,rb)}); });
        return os.apply(this,arguments); }; } }catch(e){}
    try{ win.addEventListener('hashchange',function(){ net({frame:href(win),type:'nav',url:href(win)}); }); }catch(e){}
    try{ var ps=win.history.pushState; win.history.pushState=function(){ var r=ps.apply(this,arguments); net({frame:href(win),type:'push',url:href(win)}); return r; }; }catch(e){}
    try{ doc.addEventListener('click',function(e){
      var el=e.target, hit=(el&&el.closest)?el.closest('a,button,[role=button],[role=tab],[role=link],[role=listitem],li,.sapMBtn,.sapMITBItem,.sapMObjLItem,.sapUshellTile,.sapMGT,.sapMGTileContent'):null; hit=hit||el; if(!hit) return;
      var text=((hit.innerText||hit.textContent||'')+'').trim().slice(0,80);
      var cls=(hit.className&&hit.className.baseVal===undefined)?(''+hit.className):'';
      TOP.__TAPS.push({t:Date.now(),frame:href(win),text:text,aria:(hit.getAttribute&&hit.getAttribute('aria-label'))||'',role:(hit.getAttribute&&hit.getAttribute('role'))||'',id:hit.id||'',cls:cls.slice(0,160)});
      if(TOP.__TAPS.length>80) TOP.__TAPS.shift(); sv('capTAPS',TOP.__TAPS,80);
      setTimeout(function(){ snap(win,doc,'after-tap:'+text.slice(0,40)); },1200);
    },true); }catch(e){}
    net({frame:href(win),type:'install'});
    snap(win,doc,'install');
  }
  function frames(doc,depth){ if(!doc||depth>4) return;
    var fr; try{ fr=doc.querySelectorAll('iframe,frame'); }catch(e){ return; }
    for(var i=0;i<fr.length;i++){ (function(f){ try{ var w=f.contentWindow, d=f.contentDocument||(w&&w.document); if(w&&d){ install(w,d); frames(d,depth+1); } }catch(e){} })(fr[i]); }
  }
  function sweep(){ try{ install(TOP,document); }catch(e){} try{ frames(document,0); }catch(e){} }
  TOP.__capSweep=sweep;
  sweep(); setInterval(sweep,1500);
})();
"""

        // Pull EVERY team, always: find the service base, enumerate all teams (ServiceTeamSet, plus any team
        // ids seen in captures), then fetch OrderSet unfiltered AND per-team, following __next paging, merging
        // everything. The user narrows by team/center/status afterward. %24 avoids Kotlin template issues.
        private const val PULL = """
(function(){
  var base=location.origin;
  var CAP=window.__CAP||[], NET=window.__NET||[];
  var svc={};
  CAP.concat(NET).forEach(function(r){ var u=String(r.url||''); var m=u.match(/^(https?:\/\/[^?]*?\/[A-Za-z0-9_]+_SRV)(\/|${'$'})/); if(m && /TECHNICIAN|SERVICE_TECH|PTS/i.test(m[1])) svc[m[1]]=1; });
  var bases=Object.keys(svc); if(!bases.length) bases=[base+"/publix/field_services/odata/ZPMPTS_TECHNICIAN_SRV"];
  var SB=bases[0]; bases.forEach(function(b){ if(/ZPMPTS/i.test(b)) SB=b; });
  var pages=[], cap=25, teamsBody=null, finished=false;
  function finish(){ if(finished) return; finished=true; try{ Cap.result(JSON.stringify({pages:pages,captures:CAP,net:NET,taps:window.__TAPS||[],src:window.__SRC||[],teams:teamsBody,base:SB,page:location.href})); }catch(e){} }
  setTimeout(finish, 28000); // hard watchdog: never get stuck — captures already hold the loaded data
  function tfetch(url,ms){ var ac=('AbortController' in window)?new AbortController():null; var to=setTimeout(function(){ try{ ac&&ac.abort(); }catch(e){} }, ms||10000);
    return fetch(url,{headers:{Accept:"application/json"},credentials:"include",signal:ac?ac.signal:undefined}).then(function(r){ clearTimeout(to); return r; }, function(e){ clearTimeout(to); throw e; }); }
  function orderUrl(f){ return SB+"/OrderSet?%24format=json&%24top=5000"+(f?("&%24filter="+encodeURIComponent(f)):""); }
  function paged(url,n,done){
    if(finished) return;
    tfetch(url).then(function(r){ return r.text().then(function(t){
        pages.push({url:r.url,status:r.status,body:t.slice(0,800000)});
        var nx=null; try{ var d=JSON.parse(t); nx=d&&d.d&&d.d.__next; }catch(e){}
        if(nx&&n<cap){ if(String(nx).indexOf("http")!==0) nx=base+(String(nx).charAt(0)==="/"?"":"/")+nx; paged(nx,n+1,done); } else done();
      }); })
      .catch(function(e){ pages.push({url:url,error:String(e)}); done(); });
  }
  function queueRun(q,i){ if(finished) return; if(i>=q.length){ finish(); return; } paged(q[i],0,function(){ queueRun(q,i+1); }); }
  function idsFromCaptures(){ var ids={}; CAP.forEach(function(c){ var b=String(c.body||''); var re=/"ServiceTeam(?:Id)?":"?([0-9]{2,})/g,m; while((m=re.exec(b))){ ids[m[1]]=1; } }); return Object.keys(ids); }
  function build(ids){
    var q=[orderUrl("")]; // unfiltered first (may already return every team)
    ids.slice(0,40).forEach(function(id){ q.push(orderUrl("ServiceTeam eq '"+id+"'")); });
    queueRun(q,0);
  }
  // FAST PATH: if you've saved your work centers and we know which team each belongs to, pull ONLY those
  // team(s) instead of sweeping the whole company.
  var mine={}, map={};
  try{ mine=JSON.parse(Cap.getMine()||'{}')||{}; }catch(e){}
  try{ map=JSON.parse(Cap.getMap()||'{}')||{}; }catch(e){}
  var mk=Object.keys(mine);
  if(mk.length){ var tm={}, ok=true; mk.forEach(function(w){ var id=map[w]; if(id) tm[id]=1; else ok=false; });
    if(ok && Object.keys(tm).length){ queueRun(Object.keys(tm).map(function(id){ return orderUrl("ServiceTeam eq '"+id+"'"); }),0); return; } }
  // Otherwise enumerate all teams and sweep (also learns the center→team map). Best-effort; watchdog + captures win.
  tfetch(SB+"/ServiceTeamSet?%24format=json&%24top=500",8000)
    .then(function(r){ return r.text(); })
    .then(function(t){ teamsBody=t.slice(0,200000); var ids={};
      try{ var d=JSON.parse(t); var rows=(d&&d.d&&d.d.results)||[]; rows.forEach(function(x){ var id=x.ServiceTeamId||x.ServiceTeam||x.Id; if(id) ids[String(id)]=1; }); }catch(e){}
      idsFromCaptures().forEach(function(id){ ids[id]=1; });
      build(Object.keys(ids));
    })
    .catch(function(e){ teamsBody="ERR:"+String(e); build(idsFromCaptures()); });
})();
"""

        // Auto-open the team queue by TEXT — no recording needed. Walk a default path of labels
        // (Field Service -> Team Queue), finding each control across every frame by its visible text (handles
        // truncation like "Team Que..."), clicking it, waiting to settle. Steps already past are skipped; only
        // the final "Team" tab must be found. Then pull. A saved recorded path, if any, overrides the default.
        private const val REPLAY = """
(function(){
  var DEFAULT=["PTS Service Tech","Field Service","Team Que"];
  var targets=DEFAULT;
  try{ var p=JSON.parse(Cap.getPath()||'[]'); p=(p||[]).map(function(s){ return s&&s.text; }).filter(function(x){ return x&&(''+x).trim(); }); if(p.length) targets=p; }catch(e){}
  function fire(el){ ['pointerover','pointerenter','pointerdown','mousedown','mouseup','click'].forEach(function(t){ try{ el.dispatchEvent(new MouseEvent(t,{bubbles:true,cancelable:true,view:window})); }catch(e){} }); try{ el.click(); }catch(e){} }
  var SEL='a,button,[role=button],[role=tab],[role=link],[role=listitem],li,.sapMBtn,.sapMITBItem,.sapMObjLItem,.sapUshellTile,.sapMGT,.sapMGTileContent,span,div';
  function docs(d,depth,out){ if(!d||depth>5) return; out.push(d);
    var fr; try{ fr=d.querySelectorAll('iframe,frame'); }catch(e){ return; }
    for(var i=0;i<fr.length;i++){ try{ var cd=fr[i].contentDocument||(fr[i].contentWindow&&fr[i].contentWindow.document); if(cd) docs(cd,depth+1,out); }catch(e){} }
  }
  function find(T){
    var base=(''+T).replace(/[.\u2026\s]+${'$'}/,'').trim().toLowerCase(); if(!base) return null;
    var ds=[]; docs(document,0,ds);
    var best=null,bestN=1e9;
    for(var k=0;k<ds.length;k++){ var nodes; try{ nodes=ds[k].querySelectorAll(SEL); }catch(e){ continue; }
      for(var i=0;i<nodes.length;i++){ var n=nodes[i]; try{ if(n.offsetParent===null && n.getClientRects().length===0) continue; }catch(e){}
        var tx=((n.innerText||n.textContent||'')+'').trim().toLowerCase(); if(!tx||tx.length>60) continue;
        var hit = (tx===base) || (tx.indexOf(base)===0) || (base.indexOf(tx)===0) || (base.length>=4 && tx.indexOf(base)>=0);
        if(hit){ var cnt=n.getElementsByTagName('*').length; if(cnt<bestN){ bestN=cnt; best=n; } }
      }
    }
    return best;
  }
  var i=0, clickedAny=false;
  function step(){
    if(i>=targets.length){ Cap.toast(clickedAny?'Team queue open — pulling…':'Already here — pulling…'); setTimeout(function(){ Cap.autoPull(); },1800); return; }
    var t=targets[i], last=(i===targets.length-1), tries=0, max=last?52:18;
    (function wait(){
      var el=find(t);
      if(el){ Cap.toast('→ '+t); fire(el); clickedAny=true; i++; setTimeout(step, last?2200:2000); return; }
      if(++tries>max){ if(last){ Cap.toast('Could not find the "'+t+'" tab. Open it by hand once, then Pull.'); } else { i++; setTimeout(step,80); } return; } // skip a step already past
      setTimeout(wait,250);
    })();
  }
  step();
})();
"""

        private const val RESULTS = """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<style>
 body{font:14px system-ui,Arial;margin:0;color:#1a1a1a;background:#fff}
 .bar{position:sticky;top:0;background:#1F6B4F;color:#fff;padding:10px 12px}
 .bar b{font-size:16px}
 .wrap{padding:12px}
 .chip{display:inline-block;border:1px solid #cfd8d3;border-radius:14px;padding:5px 10px;margin:3px 4px 3px 0;font-size:13px;background:#f4f6f5;cursor:pointer}
 .chip.on{background:#1F6B4F;color:#fff;border-color:#1F6B4F}
 input{font:14px system-ui;padding:8px;border:1px solid #cfd8d3;border-radius:8px;width:100%;box-sizing:border-box;margin-top:6px}
 .o{border:1px solid #e1e5e3;border-radius:10px;padding:10px;margin-top:8px}
 .o .t{font-weight:600}
 .o .m{color:#555;font-size:13px;margin-top:2px}
 .orphan{border-color:#b45309;background:#fff7ed}
 .tag{display:inline-block;font-size:11px;font-weight:700;border-radius:6px;padding:1px 6px;margin-left:6px}
 .tag.un{background:#b45309;color:#fff}.tag.wc{background:#1F6B4F;color:#fff}
 button{font:600 14px system-ui;border:1px solid #1F6B4F;border-radius:9px;padding:9px 12px;margin:8px 6px 0 0;background:#1F6B4F;color:#fff;cursor:pointer}
 button.sec{background:#fff;color:#1F6B4F}
 .hint{color:#667;font-size:12px}
</style></head><body>
<div class="bar"><b>Team Queue</b> <span id="count" class="hint" style="color:#d7efe4"></span></div>
<div class="wrap">
 <div id="teams"></div>
 <div id="wcs" style="margin-top:8px"></div>
 <div style="margin-top:6px"><span class="chip" onclick="pick('all')">All centers</span><span class="chip" onclick="pick('mine')">My centers</span><span class="chip" onclick="pick('none')">Clear</span><span class="chip" onclick="saveMine()">★ Save as my centers (faster pulls)</span></div>
 <div id="stats" style="margin-top:8px"></div>
 <div style="margin-top:8px"><span class="chip on" id="vList" onclick="setView('list')">List</span><span class="chip" id="vTech" onclick="setView('tech')">By technician</span></div>
 <input id="q" placeholder="Search store, order #, text…" oninput="render()">
 <div id="list"></div>
 <div><button class="sec" onclick="Cap.openSap()">Back to SAP</button><button class="sec" onclick="shareRaw()">Share raw JSON</button><button onclick="copyList()">Copy filtered</button></div>
 <div class="hint" id="src" style="margin-top:8px"></div>
</div>
<script>
var ORDERS=[], WC={}, SEL={}, ST={}, STSEL={}, TM={}, TMSEL={}, TMK=[], MINE={}, srcNote="";
try{ MINE=JSON.parse(Cap.getMine()||"{}")||{}; }catch(e){ MINE={}; }
function gid(x){return document.getElementById(x);}
// Orders arrive either as a plain OData JSON body OR inside a multipart batch response. This pulls the
// OrderSet records out of both: brace-match each {"d":...} blob and read its results.
function plain(d){ if(!d) return null; if(d.d&&d.d.results) return d.d.results; if(d.results) return d.results; if(Array.isArray(d)) return d; if(d.d&&d.d.OrderId) return [d.d]; return null; }
function jsonFrom(text,start){ var depth=0,inStr=false,esc=false;
  for(var i=start;i<text.length;i++){ var c=text[i];
    if(inStr){ if(esc)esc=false; else if(c==='\\')esc=true; else if(c==='"')inStr=false; }
    else { if(c==='"')inStr=true; else if(c==='{')depth++; else if(c==='}'){ depth--; if(depth===0) return {s:text.slice(start,i+1),end:i+1}; } } }
  return null;
}
function extractResults(text){ if(!text) return [];
  try{ var d=JSON.parse(text); var a=plain(d); if(a) return a; }catch(e){}
  var out=[], idx=0, p;
  while((p=text.indexOf('{"d":',idx))>=0){ var r=jsonFrom(text,p); if(!r){ idx=p+5; continue; } idx=r.end;
    var o=null; try{ o=JSON.parse(r.s); }catch(e){} var a=plain(o); if(a&&a.length) out=out.concat(a); }
  return out;
}
function load(){
  var all; try{ all=JSON.parse(Cap.data()); }catch(e){ gid("src").textContent="No data."; return; }
  var bodies=[];
  (all.pages||[]).forEach(function(p,i){ if(p.body) bodies.push({src:"feed page "+(i+1),b:p.body}); });
  if(all.direct&&all.direct.body) bodies.push({src:"direct feed",b:all.direct.body});
  (all.captures||[]).forEach(function(c){ if(c.body) bodies.push({src:"captured "+c.url,b:c.body}); });
  var seen={}, used="";
  bodies.forEach(function(x){ var arr=extractResults(x.b);
    if(!arr||!arr.length) return;
    var n=0; arr.forEach(function(o){ if(o&&o.OrderId&&!seen[o.OrderId]){ seen[o.OrderId]=1; ORDERS.push(o); n++; } });
    if(n>0&&!used) used=x.src;
  });
  // Discover every work center / district present and show them ALL by default, so a newly added
  // district appears on its own and its calls are visible without tapping anything.
  ORDERS.forEach(function(o){ var w=o.WorkCenter||"?"; WC[w]=(WC[w]||0)+1; var s=(o.StatusText||"?").trim()||"?"; ST[s]=(ST[s]||0)+1; var t=teamKey(o); TM[t]=(TM[t]||0)+1; });
  // Auto-populate EVERY team, district and status found and show them all by default, wherever you are in the
  // company — anything new appears on its own and ON. "My centers" is whatever you've saved, not a guess.
  Object.keys(TM).forEach(function(t){ TMSEL[t]=1; });
  Object.keys(ST).forEach(function(s){ STSEL[s]=1; });
  // Default the view to YOUR saved centers when set (your import focus); else show all.
  var haveMine=Object.keys(MINE).length>0;
  Object.keys(WC).forEach(function(w){ if(!haveMine || MINE[w]) SEL[w]=1; });
  // Learn which team each work center belongs to, so next Pull can fetch only your team(s). Merge with prior.
  var map={}; try{ map=JSON.parse(Cap.getMap()||"{}")||{}; }catch(e){}
  ORDERS.forEach(function(o){ if(o.WorkCenter && (o.ServiceTeam||o.ServiceTeam===0)) map[o.WorkCenter]=String(o.ServiceTeam); });
  try{ Cap.saveMap(JSON.stringify(map)); }catch(e){}
  var pages=(all.pages||[]).length;
  var mineCount=ORDERS.filter(function(o){return MINE[o.WorkCenter];}).length;
  var baseNote=all.base?(" · "+all.base):"";
  srcNote = ORDERS.length? ("Loaded "+ORDERS.length+" orders · "+Object.keys(TM).length+" team"+(Object.keys(TM).length>1?"s":"")+" · "+Object.keys(WC).length+" work centers"+(pages?(" ("+pages+" page"+(pages>1?"s":"")+")"):"")+(Object.keys(MINE).length?(". Showing your saved centers ("+mineCount+"). Next Pull fetches only their team — faster."):". Tap your work centers, then ★ Save as my centers so the next Pull is fast.")) : ("No order records yet. In SAP open Field Service, then the Team Queue (or All Teams) tab so the list loads — THEN tap Pull."+baseNote);
  renderTeams(); renderChips(); renderStatus(); render();
  gid("src").textContent = srcNote + (all.page?("  ·  "+all.page):"");
}
function teamKey(o){ return ((o.ServiceTeamName||o.ServiceTeam||"?")+"").trim()||"?"; }
function renderTeams(){
  TMK=Object.keys(TM).sort();
  gid("teams").innerHTML = '<div class="hint">Teams found (tap to toggle):</div>'+TMK.map(function(t,i){
    var on=TMSEL[t]?" on":"";
    return '<span class="chip'+on+'" onclick="toggleTm(this,'+i+')">'+esc(t)+' ('+TM[t]+')</span>';
  }).join("")+'<span class="chip" onclick="pickTm(1)">All teams</span><span class="chip" onclick="pickTm(0)">None</span>';
}
function toggleTm(el,i){ var t=TMK[i]; if(TMSEL[t]) delete TMSEL[t]; else TMSEL[t]=1; el.className="chip"+(TMSEL[t]?" on":""); render(); }
function pickTm(on){ TMSEL={}; if(on) TMK.forEach(function(t){ TMSEL[t]=1; }); renderTeams(); render(); }
function renderChips(){
  var keys=Object.keys(WC).sort();
  gid("wcs").innerHTML = '<div class="hint">Work centers found (tap to toggle). ★ = yours:</div>'+keys.map(function(w){
    var on=SEL[w]?" on":""; var star=MINE[w]?"★ ":"";
    return '<span class="chip'+on+'" onclick="toggleWc(this,\''+w+'\')">'+star+esc(w)+' ('+WC[w]+')</span>';
  }).join("");
}
var STK=[];
function renderStatus(){
  STK=Object.keys(ST).sort();
  gid("stats").innerHTML = '<div class="hint">Status (tap to toggle):</div>'+STK.map(function(s,i){
    var on=STSEL[s]?" on":"";
    return '<span class="chip'+on+'" onclick="toggleSt(this,'+i+')">'+esc(s)+' ('+ST[s]+')</span>';
  }).join("");
}
function toggleWc(el,w){ if(SEL[w]) delete SEL[w]; else SEL[w]=1; el.className="chip"+(SEL[w]?" on":""); render(); }
function toggleSt(el,i){ var s=STK[i]; if(STSEL[s]) delete STSEL[s]; else STSEL[s]=1; el.className="chip"+(STSEL[s]?" on":""); render(); }
function pick(mode){
  SEL={};
  if(mode==="all") Object.keys(WC).forEach(function(w){ SEL[w]=1; });
  else if(mode==="mine") Object.keys(WC).forEach(function(w){ if(MINE[w]) SEL[w]=1; });
  renderChips(); render();
}
function saveMine(){
  MINE={}; Object.keys(SEL).forEach(function(w){ MINE[w]=1; });
  try{ Cap.saveMine(JSON.stringify(MINE)); }catch(e){}
  renderChips(); render();
}
function match(o){
  if(!TMSEL[teamKey(o)]) return false;
  if(!SEL[o.WorkCenter||"?"]) return false;
  if(!STSEL[(o.StatusText||"?").trim()||"?"]) return false;
  var q=(gid("q").value||"").toLowerCase(); if(!q) return true;
  return [o.OrderId,o.StoreId,o.CustomerName,o.OrderText,o.WorkCenter,o.StatusText].join(" ").toLowerCase().indexOf(q)>=0;
}
function dueStr(o){ var v=o.DueDateTS||""; var m=(''+v).match(/\d{10,}/); if(!m) return ""; var d=new Date(parseInt(m[0],10)); return isNaN(d.getTime())?"":(d.getMonth()+1)+"/"+d.getDate(); }
function row(o){
  var mine=MINE[o.WorkCenter]?" orphan":"";
  var due=dueStr(o);
  return '<div class="o'+mine+'"><div class="t">'+esc(o.OrderText||"(no text)")+
    (MINE[o.WorkCenter]?'<span class="tag un">YOURS</span>':'')+'<span class="tag wc">'+esc(o.WorkCenter||"?")+'</span></div>'+
    '<div class="m">'+esc(o.StoreId||"")+' '+esc(o.CustomerName||"")+' · #'+esc(o.OrderId||"")+'</div>'+
    '<div class="m">'+esc(o.StatusText||"")+' · '+esc(o.PriorityText||"")+(due?(' · due '+due):'')+'</div></div>';
}
var view='list';
function setView(v){ view=v; gid('vList').className='chip'+(v==='list'?' on':''); gid('vTech').className='chip'+(v==='tech'?' on':''); render(); }
function techOf(o){ return (o.ServiceTech&&(''+o.ServiceTech).trim()) || '— Team queue (unassigned)'; }
function renderTech(f){
  if(!f.length) return '<div class="hint" style="margin-top:10px">Nothing matches.</div>';
  var g={}; f.forEach(function(o){ var k=techOf(o); (g[k]=g[k]||[]).push(o); });
  var keys=Object.keys(g).sort(function(a,b){ return g[b].length-g[a].length; });
  return '<div class="hint" style="margin-top:6px">'+keys.length+' technician group'+(keys.length>1?'s':'')+' in view:</div>'+keys.map(function(k){
    return '<div class="o"><div class="t">'+esc(k)+'<span class="tag wc">'+g[k].length+'</span></div>'+
      g[k].map(function(o){ return '<div class="m">#'+esc(o.OrderId||'')+' · '+esc(o.StoreId||'')+' '+esc(o.CustomerName||'')+' · '+esc(o.WorkCenter||'')+' · '+esc(o.StatusText||'')+'</div>'; }).join('')+'</div>';
  }).join('');
}
function render(){
  var f=ORDERS.filter(match);
  gid("count").textContent = f.length+" of "+ORDERS.length+" shown";
  if(view==='tech'){ gid("list").innerHTML = renderTech(f); return; }
  gid("list").innerHTML = f.length? f.map(row).join("") : '<div class="hint" style="margin-top:10px">Nothing matches. Tap more work centers or statuses, or clear the search.</div>';
}
function copyList(){
  var f=ORDERS.filter(match);
  var txt=f.map(function(o){ return [o.StoreId,o.CustomerName,"#"+o.OrderId,o.WorkCenter,o.StatusText,o.OrderText].join("  |  "); }).join("\n");
  Cap.copy(txt||"(none)");
}
function shareRaw(){ Cap.shareRaw(); }
function esc(s){ return String(s==null?"":s).replace(/[&<>"]/g,function(c){return{"&":"&amp;","<":"&lt;",">":"&gt;","\"":"&quot;"}[c];}); }
load();
</script></body></html>"""
    }
}
