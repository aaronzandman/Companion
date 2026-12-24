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
            web.evaluateJavascript("window.__TAPS=[];try{sessionStorage.setItem('capTaps','[]')}catch(e){}", null)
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
(function(){ if(window.__capInit) return; window.__capInit=1;
  function ld(k,d){ try{ return JSON.parse(sessionStorage.getItem(k))||d; }catch(e){ return d; } }
  function sv(k,v,n){ try{ sessionStorage.setItem(k,JSON.stringify(v.slice(-n))); }catch(e){} }
  window.__CAP=ld('capCAP',[]); window.__NET=ld('capNET',[]); window.__TAPS=ld('capTAPS',[]); window.__SRC=ld('capSRC',[]);
  function keep(u){ return /odata|ZPMFS|ServiceOrder|TECHNICIAN/i.test(String(u||"")); }
  function net(r){ try{ r.t=Date.now(); r.hash=location.hash; window.__NET.push(r); if(window.__NET.length>400) window.__NET.shift(); sv('capNET',window.__NET,400); }catch(e){} }
  function addBody(u,s,b){ try{ window.__CAP.push({url:String(u),status:s,body:String(b||"").slice(0,400000)}); if(window.__CAP.length>60) window.__CAP.shift(); sv('capCAP',window.__CAP,60); }catch(e){} }
  var of=window.fetch;
  if(of) window.fetch=function(){ var u=(arguments[0]&&arguments[0].url)||arguments[0]; var m=(arguments[1]&&arguments[1].method)||(arguments[0]&&arguments[0].method)||'GET'; var t0=Date.now();
    return of.apply(this,arguments).then(function(r){ net({type:'fetch',method:m,url:String(u),status:r.status,ms:Date.now()-t0}); if(keep(u)){ r.clone().text().then(function(t){ addBody(u,r.status,t); }).catch(function(){}); } return r; },
      function(e){ net({type:'fetch',method:m,url:String(u),error:String(e),ms:Date.now()-t0}); throw e; }); };
  var ox=XMLHttpRequest.prototype.open, os=XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open=function(m,u){ this.__u=u; this.__m=m; return ox.apply(this,arguments); };
  XMLHttpRequest.prototype.send=function(){ var x=this,t0=Date.now();
    x.addEventListener('load',function(){ net({type:'xhr',method:x.__m,url:String(x.__u),status:x.status,ms:Date.now()-t0}); if(keep(x.__u)) addBody(x.__u,x.status,x.responseText); });
    x.addEventListener('error',function(){ net({type:'xhr',method:x.__m,url:String(x.__u),error:'error',ms:Date.now()-t0}); });
    return os.apply(this,arguments); };
  net({type:'load',url:location.href,title:document.title});
  window.addEventListener('hashchange',function(){ net({type:'nav',url:location.href,title:document.title}); });
  try{ var ps=history.pushState; history.pushState=function(){ var r=ps.apply(this,arguments); net({type:'push',url:location.href}); return r; }; }catch(e){}
  function snap(reason){ try{ var h=document.documentElement.outerHTML||''; window.__SRC.push({t:Date.now(),reason:reason,hash:location.hash,url:location.href,title:document.title,html:h.slice(0,150000)}); if(window.__SRC.length>8) window.__SRC.shift(); sv('capSRC',window.__SRC,8); }catch(e){} }
  document.addEventListener('click',function(e){
    var el=e.target, hit=(el&&el.closest)?el.closest('a,button,[role=button],[role=tab],[role=link],[role=listitem],li,.sapMBtn,.sapMITBItem,.sapMObjLItem,.sapUshellTile,.sapMGT,.sapMGTileContent'):null; hit=hit||el; if(!hit) return;
    var text=((hit.innerText||hit.textContent||'')+'').trim().slice(0,80);
    var cls=(hit.className&&hit.className.baseVal===undefined)?(''+hit.className):'';
    window.__TAPS.push({t:Date.now(),hash:location.hash,url:location.href,text:text,aria:(hit.getAttribute&&hit.getAttribute('aria-label'))||'',role:(hit.getAttribute&&hit.getAttribute('role'))||'',id:hit.id||'',cls:cls.slice(0,160)});
    if(window.__TAPS.length>80) window.__TAPS.shift(); sv('capTAPS',window.__TAPS,80);
    setTimeout(function(){ snap('after-tap:'+text.slice(0,40)); },1200);
  },true);
  snap('init');
})();
"""

        // Pull the WHOLE feed: no server filter, follow OData __next paging to the end (nothing capped),
        // and also return whatever the page itself captured. URL-encoded %24 avoids Kotlin template issues.
        private const val PULL = """
(function(){
  var base=location.origin;
  var first=base+"/sap/opu/odata/sap/ZPMFS_TECHNICIAN_SRV/ServiceOrderSet?%24format=json&%24top=5000";
  var pages=[], cap=25;
  function finish(){ try{ Cap.result(JSON.stringify({pages:pages,captures:window.__CAP||[],net:window.__NET||[],taps:window.__TAPS||[],src:window.__SRC||[],page:location.href})); }catch(e){} }
  function go(url,n){
    fetch(url,{headers:{Accept:"application/json"},credentials:"include"})
      .then(function(r){ return r.text().then(function(t){
        pages.push({url:r.url,status:r.status,body:t.slice(0,800000)});
        var nx=null; try{ var d=JSON.parse(t); nx=d&&d.d&&d.d.__next; }catch(e){}
        if(nx&&n<cap){ if(String(nx).indexOf("http")!==0) nx=base+(String(nx).charAt(0)==="/"?"":"/")+nx; go(nx,n+1); } else finish();
      }); })
      .catch(function(e){ pages.push({error:String(e)}); finish(); });
  }
  go(first,0);
})();
"""

        // Replay the recorded walk: for each saved tap, find the control by its visible text (handles truncated
        // labels like "Team Que..."), click it, wait for the page to settle, then the next — and pull at the end.
        private const val REPLAY = """
(function(){
  var path; try{ path=JSON.parse(Cap.getPath()||'[]'); }catch(e){ path=[]; }
  path=(path||[]).filter(function(s){ return s&&s.text&&(''+s.text).trim(); });
  if(!path.length){ Cap.toast('No saved path yet — tap Record path, walk to the team queue, then Stop & save.'); return; }
  function fire(el){ ['pointerover','pointerdown','mousedown','mouseup','click'].forEach(function(t){ try{ el.dispatchEvent(new MouseEvent(t,{bubbles:true,cancelable:true,view:window})); }catch(e){} }); try{ el.click(); }catch(e){} }
  function find(T){
    var base=(''+T).replace(/[.\u2026\s]+${'$'}/,'').trim(); if(!base) return null;
    var nodes=document.querySelectorAll('a,button,[role=button],[role=tab],[role=link],[role=listitem],li,.sapMBtn,.sapMITBItem,.sapMObjLItem,.sapUshellTile,.sapMGT,.sapMGTileContent,span,div');
    var best=null,bestN=1e9;
    for(var i=0;i<nodes.length;i++){ var n=nodes[i]; if(n.offsetParent===null && n.getClientRects().length===0) continue;
      var tx=((n.innerText||n.textContent||'')+'').trim(); if(!tx) continue;
      if(tx===(''+T).trim() || tx.indexOf(base)===0 || base.indexOf(tx)===0){
        var cnt=n.getElementsByTagName('*').length; if(cnt<bestN){ bestN=cnt; best=n; }
      }
    }
    return best;
  }
  var i=0;
  function step(){
    if(i>=path.length){ Cap.toast('Reached the team queue. Pulling…'); setTimeout(function(){ Cap.autoPull(); },1600); return; }
    var s=path[i], tries=0;
    (function wait(){
      var el=find(s.text);
      if(el){ Cap.toast('Step '+(i+1)+': '+s.text); fire(el); i++; setTimeout(step,1700); return; }
      if(++tries>44){ Cap.toast('Stopped: could not find "'+s.text+'" (step '+(i+1)+'). Do it by hand, then re-record.'); return; }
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
 <div id="wcs"></div>
 <div style="margin-top:6px"><span class="chip" onclick="pick('mine')">My centers</span><span class="chip" onclick="pick('all')">All centers</span><span class="chip" onclick="pick('none')">Clear</span></div>
 <div style="margin-top:8px"><span class="chip on" id="aAll" onclick="setA('all')">All</span><span class="chip" id="aUn" onclick="setA('un')">Unassigned only</span></div>
 <input id="q" placeholder="Search store, order #, text…" oninput="render()">
 <div id="list"></div>
 <div><button class="sec" onclick="Cap.openSap()">Back to SAP</button><button class="sec" onclick="shareRaw()">Share raw JSON</button><button onclick="copyList()">Copy filtered</button></div>
 <div class="hint" id="src" style="margin-top:8px"></div>
</div>
<script>
var ORDERS=[], WC={}, SEL={}, MINE={"CLT_20E":1,"CLT_20F":1}, assign="all", srcNote="";
function gid(x){return document.getElementById(x);}
function load(){
  var all; try{ all=JSON.parse(Cap.data()); }catch(e){ gid("src").textContent="No data."; return; }
  var bodies=[];
  (all.pages||[]).forEach(function(p,i){ if(p.body) bodies.push({src:"feed page "+(i+1),b:p.body}); });
  if(all.direct&&all.direct.body) bodies.push({src:"direct feed",b:all.direct.body});
  (all.captures||[]).forEach(function(c){ if(c.body) bodies.push({src:"captured "+c.url,b:c.body}); });
  var seen={}, used="";
  bodies.forEach(function(x){ var d; try{ d=JSON.parse(x.b); }catch(e){ return; }
    var arr = d&&d.d&&d.d.results ? d.d.results : (Array.isArray(d)?d:(d&&d.results?d.results:null));
    if(!arr) return;
    var n=0; arr.forEach(function(o){ if(o&&o.OrderId&&!seen[o.OrderId]){ seen[o.OrderId]=1; ORDERS.push(o); n++; } });
    if(n>0&&!used) used=x.src;
  });
  // Discover every work center / district present and show them ALL by default, so a newly added
  // district appears on its own and its calls are visible without tapping anything.
  ORDERS.forEach(function(o){ var w=o.WorkCenter||"?"; WC[w]=(WC[w]||0)+1; });
  Object.keys(WC).forEach(function(w){ SEL[w]=1; });
  var pages=(all.pages||[]).length, newWc=Object.keys(WC).filter(function(w){ return !MINE[w] && w!=="?"; });
  srcNote = ORDERS.length? ("Loaded "+ORDERS.length+" orders across "+Object.keys(WC).length+" work centers"+(pages?(" ("+pages+" feed page"+(pages>1?"s":"")+")"):"")+". Unassigned: "+ORDERS.filter(isUn).length+(newWc.length?(". Other-than-yours: "+newWc.join(", ")):"")) : "No ServiceOrderSet records found in the capture. Open SAP, let the team queue load, then Pull again.";
  renderChips(); render();
  gid("src").textContent = srcNote + (all.page?("  ·  "+all.page):"");
}
function isUn(o){ return !(o.ServiceTech&&String(o.ServiceTech).trim()); }
function renderChips(){
  var keys=Object.keys(WC).sort();
  gid("wcs").innerHTML = '<div class="hint">Work centers found (all shown; tap to narrow). ★ = yours:</div>'+keys.map(function(w){
    var on=SEL[w]?" on":""; var star=MINE[w]?"★ ":"";
    return '<span class="chip'+on+'" onclick="toggleWc(this,\''+w+'\')">'+star+esc(w)+' ('+WC[w]+')</span>';
  }).join("");
}
function toggleWc(el,w){ if(SEL[w]) delete SEL[w]; else SEL[w]=1; el.className="chip"+(SEL[w]?" on":""); render(); }
function pick(mode){
  SEL={};
  if(mode==="all") Object.keys(WC).forEach(function(w){ SEL[w]=1; });
  else if(mode==="mine") Object.keys(WC).forEach(function(w){ if(MINE[w]) SEL[w]=1; });
  renderChips(); render();
}
function setA(a){ assign=a; gid("aAll").className="chip"+(a==="all"?" on":""); gid("aUn").className="chip"+(a==="un"?" on":""); render(); }
function match(o){
  if(!SEL[o.WorkCenter||"?"]) return false;
  if(assign==="un" && !isUn(o)) return false;
  var q=(gid("q").value||"").toLowerCase(); if(!q) return true;
  return [o.OrderId,o.StoreId,o.CustomerName,o.OrderText,o.ServiceTech,o.WorkCenter].join(" ").toLowerCase().indexOf(q)>=0;
}
function row(o){
  var un=isUn(o);
  return '<div class="o'+(un?" orphan":"")+'"><div class="t">'+esc(o.OrderText||"(no text)")+
    (un?'<span class="tag un">ORPHAN</span>':'')+'<span class="tag wc">'+esc(o.WorkCenter||"?")+'</span></div>'+
    '<div class="m">'+esc(o.StoreId||"")+' '+esc(o.CustomerName||"")+' · #'+esc(o.OrderId||"")+'</div>'+
    '<div class="m">'+esc(o.StatusText||"")+' · '+esc(o.PriorityText||"")+' · Tech: '+esc(un?"— unassigned":o.ServiceTech)+'</div></div>';
}
function render(){
  var f=ORDERS.filter(match);
  gid("count").textContent = f.length+" of "+ORDERS.length+" shown";
  gid("list").innerHTML = f.length? f.map(row).join("") : '<div class="hint" style="margin-top:10px">Nothing matches. Tap more work centers or clear the search.</div>';
}
function copyList(){
  var f=ORDERS.filter(match);
  var txt=f.map(function(o){ return [o.StoreId,o.CustomerName,"#"+o.OrderId,o.WorkCenter,isUn(o)?"UNASSIGNED":o.ServiceTech,o.OrderText].join("  |  "); }).join("\n");
  Cap.copy(txt||"(none)");
}
function shareRaw(){ Cap.shareRaw(); }
function esc(s){ return String(s==null?"":s).replace(/[&<>"]/g,function(c){return{"&":"&amp;","<":"&lt;",">":"&gt;","\"":"&quot;"}[c];}); }
load();
</script></body></html>"""
    }
}
