package ai.facetalk.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlarmManager;
import android.app.DownloadManager;
import android.app.PendingIntent;
import android.app.PictureInPictureParams;
import android.app.UiModeManager;
import android.app.SearchManager;
import android.media.AudioManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.ClipData;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Rational;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import android.view.View;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.core.content.FileProvider;
import androidx.media3.common.C;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.Tracks;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.PlayerView;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.UUID;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class MainActivity extends Activity {
    private static final class ChunkedRangeDataSourceFactory implements DataSource.Factory {
        private final DataSource.Factory upstreamFactory;
        private final long chunkBytes;
        ChunkedRangeDataSourceFactory(DataSource.Factory upstreamFactory,long chunkBytes){
            this.upstreamFactory=upstreamFactory;
            this.chunkBytes=Math.max(1024L*1024L,chunkBytes);
        }
        @Override public DataSource createDataSource(){
            return new ChunkedRangeDataSource(upstreamFactory,chunkBytes);
        }
    }
    private static final class ChunkedRangeDataSource implements DataSource {
        private final DataSource.Factory factory;
        private final long chunkBytes;
        private final List<TransferListener> listeners=new ArrayList<>();
        private DataSource current;
        private DataSpec original;
        private long nextPosition;
        private long remaining=C.LENGTH_UNSET;
        private long chunkRemaining=0L;
        private boolean terminalChunk=false;
        private Uri uri;
        private Map<String,List<String>> responseHeaders=Collections.emptyMap();

        ChunkedRangeDataSource(DataSource.Factory factory,long chunkBytes){
            this.factory=factory;
            this.chunkBytes=chunkBytes;
        }
        @Override public void addTransferListener(TransferListener listener){
            if(listener==null)return;
            listeners.add(listener);
            if(current!=null)current.addTransferListener(listener);
        }
        @Override public long open(DataSpec dataSpec) throws IOException {
            closeCurrent();
            original=dataSpec;
            nextPosition=dataSpec.position;
            remaining=dataSpec.length;
            terminalChunk=false;
            openNextChunk();
            return dataSpec.length;
        }
        private void openNextChunk() throws IOException {
            long requestLength=remaining==C.LENGTH_UNSET?chunkBytes:Math.min(chunkBytes,remaining);
            if(requestLength<=0L){
                chunkRemaining=0L;
                terminalChunk=true;
                return;
            }
            DataSpec chunkSpec=original.buildUpon().setPosition(nextPosition).setLength(requestLength).build();
            current=factory.createDataSource();
            for(TransferListener listener:listeners)current.addTransferListener(listener);
            long opened=current.open(chunkSpec);
            uri=current.getUri();
            responseHeaders=current.getResponseHeaders();
            long actual=opened==C.LENGTH_UNSET?requestLength:Math.min(requestLength,Math.max(0L,opened));
            chunkRemaining=actual;
            terminalChunk=opened!=C.LENGTH_UNSET&&opened<requestLength;
            Log.d("AbajCinemaRange","open range pos="+nextPosition+" len="+requestLength+" opened="+opened);
        }
        @Override public int read(byte[] buffer,int offset,int length) throws IOException {
            if(length==0)return 0;
            while(true){
                if(current==null)return C.RESULT_END_OF_INPUT;
                if(chunkRemaining==0L){
                    if(terminalChunk||remaining==0L)return C.RESULT_END_OF_INPUT;
                    closeCurrent();
                    openNextChunk();
                    if(current==null)return C.RESULT_END_OF_INPUT;
                }
                int ask=(int)Math.min((long)length,chunkRemaining);
                int read=current.read(buffer,offset,ask);
                if(read==C.RESULT_END_OF_INPUT){
                    terminalChunk=true;
                    chunkRemaining=0L;
                    continue;
                }
                if(read>0){
                    nextPosition+=read;
                    chunkRemaining-=read;
                    if(remaining!=C.LENGTH_UNSET)remaining=Math.max(0L,remaining-read);
                }
                return read;
            }
        }
        @Override public Uri getUri(){return uri;}
        @Override public Map<String,List<String>> getResponseHeaders(){return responseHeaders;}
        @Override public void close() throws IOException {
            closeCurrent();
            original=null;
            uri=null;
            responseHeaders=Collections.emptyMap();
            chunkRemaining=0L;
            remaining=C.LENGTH_UNSET;
            terminalChunk=false;
        }
        private void closeCurrent() throws IOException {
            if(current!=null){
                DataSource old=current;
                current=null;
                old.close();
            }
        }
    }
    private static final int FILE_CHOOSER_REQUEST=4101, MEDIA_PERMISSION_REQUEST=4102;
    private WebView webView; private ValueCallback<Uri[]> fileCallback; private PermissionRequest pendingWebPermission;
    private View customView; private WebChromeClient.CustomViewCallback customViewCallback;
    private FrameLayout fullscreenContainer;
    private PlayerView nativeProbeView;
    // Independent mobile cinema player. TV native playback remains unchanged.
    private PlayerView mobileCinemaView;
    private ExoPlayer mobileCinemaPlayer;
    private boolean nativeProbeTextureSurface=false;
    private boolean nativeCinemaPlayback=false;
    private FrameLayout nativeAdCover;
    private boolean nativeAdMuted=false;
    private boolean nativeAdFrameBusy=false;
    private long nativeAdFrameEpoch=0L;
    private final java.util.concurrent.ExecutorService adFrameExecutor=Executors.newSingleThreadExecutor();
    private ExoPlayer nativeProbePlayer;
    private volatile long nativeIptvLastFrameAt=0L;
    private long nativeIptvWatchGeneration=0L;
    private long lastStandaloneWebRecoveryAt=0L;
    private long nativeSeekGeneration=0L;
    private volatile long nativeProbeStartedAt=0L;
    private volatile String nativeProbeUrl="";
    private volatile long nativeCinemaLastLocalRecoverAt=0L;
    private volatile boolean nativeCinemaEverReady=false;
    private volatile long nativeCinemaLastProgressMs=0L;
    private SharedPreferences prefs; private boolean telegramLaunchAttempted=false; private boolean isTv=false; private long lastTvBackAt=0L;
    private long pendingApkDownloadId=-1L; private Uri pendingApkUri; private BroadcastReceiver downloadReceiver;
    private volatile boolean updateCheckRunning=false, updateDownloadRunning=false; private long lastUpdateCheckAt=0L;
    private long lastTvDpadDispatchAt=0L;
    private volatile String expectedStandaloneApkSha256="";
    private volatile long expectedStandaloneApkSize=0L;
    private final Handler updateHandler=new Handler(Looper.getMainLooper());
    private final ScheduledExecutorService tvWatchdogExecutor=Executors.newSingleThreadScheduledExecutor();
    private volatile long lastWebHeartbeatAt=System.currentTimeMillis();
    private volatile long lastTvChannelKeyAt=0L;
    private volatile boolean activityResumed=false;
    private volatile boolean pipPlaybackActive=false;
    private volatile boolean tvRecoveryQueued=false;
    private volatile long tvRecoveryStartedAt=0L;
    private WebView cinemaResolverWebView;
    private final Handler cinemaResolverHandler=new Handler(Looper.getMainLooper());
    private volatile String cinemaResolverRequestId="";
    private volatile String cinemaResolverTransport="";
    private volatile boolean cinemaResolverDone=false;
    private volatile String pendingExternalMediaUrl="";
    private volatile String pendingExternalMediaTitle="";
    private volatile String pendingExternalMediaHeaders="{}";
    private int externalMediaDeliveryAttempts=0;
    private final Handler externalMediaDeliveryHandler=new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ConcurrentHashMap<String,Object> lazyCinemaNodes=new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong lazyCinemaNodeSeq=new java.util.concurrent.atomic.AtomicLong(1L);
    private String decodeCinemaIntentPart(String raw,int index){
        try{
            String[] parts=(raw==null?"":raw).split(",",-1);
            if(index<0||index>=parts.length)return "";
            String value=parts[index].replace("\n","").trim();
            if(value.isEmpty())return "";
            byte[] data=android.util.Base64.decode(value,android.util.Base64.DEFAULT);
            return new String(data,java.nio.charset.StandardCharsets.UTF_8).trim();
        }catch(Exception e){return "";}
    }
    private String cinemaSourceId(String rawIntent){
        try{
            String[] parts=(rawIntent==null?"":rawIntent).split(",",-1);
            return parts.length>0?parts[0].trim():"";
        }catch(Exception e){return "";}
    }
    private String cinemaArticleUrl(String rawIntent){
        try{
            String source=cinemaSourceId(rawIntent);
            String article=decodeCinemaIntentPart(rawIntent,1);
            if(article.isEmpty())return "";
            String low=article.toLowerCase(java.util.Locale.US);
            if(low.startsWith("http://")||low.startsWith("https://"))return article;
            if("4".equals(source)){
                if(article.startsWith("/"))article=article.substring(1);
                if(article.startsWith("movies/"))article=article.substring("movies/".length());
                return "https://w127.zona.plus/movies/embed/"+article;
            }
            if("13".equals(source)){
                if(!article.startsWith("/"))article="/"+article;
                return "https://zonafilm.ru"+article;
            }
            return "";
        }catch(Exception e){return "";}
    }
    private String cinemaArticleUrl(String rawIntent,String provider){
        String direct=cinemaArticleUrl(rawIntent);
        if(direct!=null&&!direct.trim().isEmpty())return direct;
        try{
            String article=decodeCinemaIntentPart(rawIntent,1);
            if(article.isEmpty())return "";
            String p=provider==null?"":provider.trim().toUpperCase(java.util.Locale.US);
            if("ZOMBIE".equals(p)){
                return "https://api.zombie-film.live/v2/franchise/view/?findBy=init&slug="+
                    Uri.encode(article)+"&ref=https:%2F%2Fzombie-film.live";
            }
        }catch(Exception ignored){}
        return "";
    }
    private boolean cinemaStreamMatches(String url,String transport){
        if(url==null)return false;
        String u=url.toLowerCase();
        if(!(u.startsWith("http://")||u.startsWith("https://")))return false;
        if("HLS".equals(transport))return u.contains(".m3u8")||u.contains("hls=")||u.contains("/hls/");
        if("DASH".equals(transport))return u.contains(".mpd")||u.contains("dash=")||u.contains("/dash/");
        if("MP4".equals(transport))return u.contains(".mp4")||u.contains("format=mp4")||u.contains("type=video/mp4");
        return u.contains(".m3u8")||u.contains(".mpd")||u.contains(".mp4")||u.contains("/hls/")||u.contains("/dash/");
    }
    private void finishCinemaResolve(String requestId,String url){
        finishCinemaResolve(requestId,url,null);
    }
    private void finishCinemaResolve(String requestId,String url,org.json.JSONObject headers){
        if(requestId==null||!requestId.equals(cinemaResolverRequestId)||cinemaResolverDone)return;
        cinemaResolverDone=true;
        final String resolved=url==null?"":url.trim();
        final String headerJson=headers==null?"{}":headers.toString();
        cinemaResolverHandler.removeCallbacksAndMessages(null);
        runOnUiThread(()->{
            try{
                if(cinemaResolverWebView!=null){
                    try{cinemaResolverWebView.stopLoading();}catch(Exception ignored){}
                    try{fullscreenContainer.removeView(cinemaResolverWebView);}catch(Exception ignored){}
                    try{cinemaResolverWebView.destroy();}catch(Exception ignored){}
                    cinemaResolverWebView=null;
                }
                if(webView!=null){
                    String js="window.__abajCinemaResolved&&window.__abajCinemaResolved("+
                        JSONObject.quote(requestId)+","+JSONObject.quote(resolved)+","+headerJson+");";
                    webView.evaluateJavascript(js,null);
                }
            }catch(Exception ignored){}
        });
    }
    private String jsonText(org.json.JSONObject o,String... keys){
        if(o==null||keys==null)return "";
        for(String k:keys){
            try{
                if(!o.has(k)||o.isNull(k))continue;
                String v=String.valueOf(o.opt(k)).trim();
                if(!v.isEmpty()&&!"null".equalsIgnoreCase(v))return v;
            }catch(Exception ignored){}
        }
        return "";
    }
    private void collectFilmixStreams(Object node,String inherited,java.util.ArrayList<String[]> out){
        if(node==null||out==null)return;
        try{
            if(node instanceof org.json.JSONArray){
                org.json.JSONArray a=(org.json.JSONArray)node;
                for(int i=0;i<a.length();i++)collectFilmixStreams(a.opt(i),inherited,out);
                return;
            }
            if(node instanceof org.json.JSONObject){
                org.json.JSONObject o=(org.json.JSONObject)node;
                String own=jsonText(o,"name","title","translation","translator","quality","label");
                String label=own.isEmpty()?inherited:(inherited.isEmpty()?own:inherited+" "+own);
                java.util.Iterator<String> it=o.keys();
                while(it.hasNext()){
                    String k=it.next();
                    Object v=o.opt(k);
                    if(v instanceof org.json.JSONObject||v instanceof org.json.JSONArray){
                        collectFilmixStreams(v,label,out);
                    }else if(v instanceof String){
                        String u=((String)v).trim().replace("\\/","/");
                        String low=u.toLowerCase();
                        if((low.startsWith("http://")||low.startsWith("https://"))&&
                           (low.contains(".mp4")||low.contains(".m3u8")||low.contains(".mpd")||
                            low.contains("/hls/")||low.contains("/dash/"))){
                            out.add(new String[]{u,label+" "+k});
                        }else if((u.startsWith("{")&&u.endsWith("}"))||(u.startsWith("[")&&u.endsWith("]"))){
                            try{
                                Object nested=u.startsWith("{")?new org.json.JSONObject(u):new org.json.JSONArray(u);
                                collectFilmixStreams(nested,label,out);
                            }catch(Exception ignored){}
                        }
                    }
                }
            }
        }catch(Exception ignored){}
    }
    private String pickFilmixStream(java.util.ArrayList<String[]> rows,String transport,String quality){
        if(rows==null||rows.isEmpty())return "";
        String tr=transport==null?"":transport.toUpperCase();
        String q=quality==null?"":quality.toUpperCase().replace("P","");
        int best=-9999; String bestUrl="";
        for(String[] r:rows){
            if(r==null||r.length<1)continue;
            String u=r[0]==null?"":r[0].trim();
            if(u.isEmpty())continue;
            String low=u.toLowerCase();
            String meta=(r.length>1&&r[1]!=null?r[1]:"").toUpperCase()+" "+u.toUpperCase();
            int score=0;
            if("MP4".equals(tr)&&low.contains(".mp4"))score+=80;
            if("HLS".equals(tr)&&(low.contains(".m3u8")||low.contains("/hls/")))score+=80;
            if("DASH".equals(tr)&&(low.contains(".mpd")||low.contains("/dash/")))score+=80;
            if(!q.isEmpty()&&meta.contains(q))score+=60;
            if(meta.contains("2160")||meta.contains("4K"))score+=4;
            else if(meta.contains("1080"))score+=3;
            else if(meta.contains("720"))score+=2;
            else if(meta.contains("480"))score+=1;
            if(score>best){best=score;bestUrl=u;}
        }
        return bestUrl;
    }
    private void resolveFilmixStreamInternal(String rawIntent,String transport,String quality,String requestId){
        final String filmixId=decodeCinemaIntentPart(rawIntent,1);
        if(filmixId.isEmpty()){finishCinemaResolve(requestId,"");return;}
        cinemaResolverRequestId=requestId;
        cinemaResolverTransport=transport;
        cinemaResolverDone=false;
        new Thread(()->{
            HttpURLConnection c=null; BufferedReader br=null;
            String resolved="";
            try{
                URL u=new URL("https://filmix.moe/api/v2/movie/p-links/"+Uri.encode(filmixId));
                c=(HttpURLConnection)u.openConnection();
                c.setConnectTimeout(7000); c.setReadTimeout(10000); c.setRequestMethod("GET");
                c.setRequestProperty("Accept","application/json");
                c.setRequestProperty("X-Requested-With","XMLHttpRequest");
                c.setRequestProperty("Referer","https://filmix.moe/");
                c.setRequestProperty("User-Agent","Mozilla/5.0 (Android) AbajTV/"+BuildConfig.VERSION_NAME);
                String cookie=CookieManager.getInstance().getCookie("https://filmix.moe/");
                if(cookie!=null&&!cookie.trim().isEmpty())c.setRequestProperty("Cookie",cookie);
                InputStream in=(c.getResponseCode()>=200&&c.getResponseCode()<400)?c.getInputStream():c.getErrorStream();
                if(in!=null){
                    br=new BufferedReader(new InputStreamReader(in,java.nio.charset.StandardCharsets.UTF_8));
                    StringBuilder sb=new StringBuilder(); String line;
                    while((line=br.readLine())!=null)sb.append(line);
                    String body=sb.toString().trim();
                    Object root=body.startsWith("[")?new org.json.JSONArray(body):new org.json.JSONObject(body);
                    java.util.ArrayList<String[]> streams=new java.util.ArrayList<>();
                    collectFilmixStreams(root,"",streams);
                    resolved=pickFilmixStream(streams,transport,quality);
                }
            }catch(Exception e){Log.w("AbajCinema","filmix resolve "+e.getClass().getSimpleName());}
            finally{
                if(br!=null)try{br.close();}catch(Exception ignored){}
                if(c!=null)try{c.disconnect();}catch(Exception ignored){}
            }
            final String out=resolved;
            runOnUiThread(()->finishCinemaResolve(requestId,out));
        },"abaj-filmix-stream").start();
    }
    private void resolveCinemaStreamInternal(String rawIntent,String provider,String transport,String quality,String requestId){
        final String source=cinemaSourceId(rawIntent);
        final String normalizedProvider=provider==null?"":provider.trim().toUpperCase(java.util.Locale.US);
        cinemaResolverRequestId=requestId;
        cinemaResolverTransport=transport;
        cinemaResolverDone=false;

        // First ask the installed LazyMedia parser for its real video tree.
        // This preserves provider logic such as translation/season/episode/quality
        // and avoids guessing a stream from an embedded web page.
        if(!normalizedProvider.isEmpty()){
            try{
                org.json.JSONArray nativeRows="FILMIX".equals(normalizedProvider)
                    ?lazyFilmixReflectOptions(rawIntent)
                    :lazyProviderReflectOptions(rawIntent,normalizedProvider);
                if(nativeRows!=null&&nativeRows.length()>0){
                    java.util.ArrayList<org.json.JSONObject> candidates=new java.util.ArrayList<>();
                    for(int i=0;i<nativeRows.length();i++){
                        org.json.JSONObject row=nativeRows.optJSONObject(i);
                        if(row==null)continue;
                        String u=row.optString("url","");
                        if(!(u.startsWith("http://")||u.startsWith("https://")))continue;
                        candidates.add(row);
                    }
                    if(!candidates.isEmpty()){
                        String wantedTransport=transport==null?"":transport.trim().toUpperCase(java.util.Locale.US);
                        String wantedQuality=quality==null?"":quality.trim().toUpperCase(java.util.Locale.US);
                        org.json.JSONObject bestRow=null;
                        for(org.json.JSONObject row:candidates){
                            String u=row.optString("url","");
                            String q=row.optString("quality","").toUpperCase(java.util.Locale.US);
                            String f=row.optString("format","").toUpperCase(java.util.Locale.US);
                            String n=row.optString("name","").toUpperCase(java.util.Locale.US);
                            boolean transportOk=wantedTransport.isEmpty()||"AUTO".equals(wantedTransport)||
                                f.contains(wantedTransport)||
                                ("HLS".equals(wantedTransport)&&u.toLowerCase(java.util.Locale.US).contains(".m3u8"))||
                                ("DASH".equals(wantedTransport)&&u.toLowerCase(java.util.Locale.US).contains(".mpd"))||
                                ("MP4".equals(wantedTransport)&&u.toLowerCase(java.util.Locale.US).contains(".mp4"));
                            boolean qualityOk=wantedQuality.isEmpty()||q.contains(wantedQuality)||n.contains(wantedQuality);
                            if(transportOk&&qualityOk){bestRow=row;break;}
                            if(bestRow==null&&transportOk)bestRow=row;
                            if(bestRow==null)bestRow=row;
                        }
                        if(bestRow!=null){
                            String best=bestRow.optString("url","");
                            org.json.JSONObject headers=bestRow.optJSONObject("headers");
                            finishCinemaResolve(requestId,best,headers);
                            return;
                        }
                    }
                }
            }catch(Throwable e){
                Log.w("AbajCinema","native provider resolve fallback "+normalizedProvider+" "+
                    e.getClass().getSimpleName()+" "+String.valueOf(e.getMessage()));
            }
        }

        final String articleUrl=cinemaArticleUrl(rawIntent,provider);
        if(articleUrl.isEmpty()){
            if("FILMIX".equals(normalizedProvider)){
                resolveFilmixStreamInternal(rawIntent,transport,quality,requestId);
            }else{
                finishCinemaResolve(requestId,"");
            }
            return;
        }
        runOnUiThread(()->{
            try{
                if(cinemaResolverWebView!=null){
                    try{fullscreenContainer.removeView(cinemaResolverWebView);}catch(Exception ignored){}
                    try{cinemaResolverWebView.destroy();}catch(Exception ignored){}
                }
                WebView resolver=new WebView(MainActivity.this);
                cinemaResolverWebView=resolver;
                WebSettings ws=resolver.getSettings();
                ws.setJavaScriptEnabled(true);
                ws.setDomStorageEnabled(true);
                ws.setMediaPlaybackRequiresUserGesture(false);
                ws.setLoadsImagesAutomatically(false);
                if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.LOLLIPOP)ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
                try{ws.setUserAgentString(webView!=null?webView.getSettings().getUserAgentString():ws.getUserAgentString());}catch(Exception ignored){}
                resolver.setBackgroundColor(Color.TRANSPARENT);
                resolver.setAlpha(0.01f);
                FrameLayout.LayoutParams lp=new FrameLayout.LayoutParams(2,2);
                lp.leftMargin=-10;lp.topMargin=-10;
                fullscreenContainer.addView(resolver,lp);
                resolver.setWebChromeClient(new WebChromeClient());
                resolver.setWebViewClient(new WebViewClient(){
                    private int followHops=0;
                    private void inspect(String u){
                        if(!cinemaResolverDone&&cinemaStreamMatches(u,cinemaResolverTransport)){
                            finishCinemaResolve(requestId,u);
                        }
                    }
                    @Override public void onLoadResource(WebView view,String url){
                        inspect(url);
                        super.onLoadResource(view,url);
                    }
                    @Override public WebResourceResponse shouldInterceptRequest(WebView view,WebResourceRequest request){
                        try{if(request!=null&&request.getUrl()!=null)inspect(request.getUrl().toString());}catch(Exception ignored){}
                        return super.shouldInterceptRequest(view,request);
                    }
                    @Override public void onPageFinished(WebView view,String url){
                        super.onPageFinished(view,url);
                        try{
                            view.evaluateJavascript(
                                "(function(){try{"+
                                "var els=[...document.querySelectorAll('video,video source,source,a,button,[class*=play],[id*=play]')];"+
                                "for(var i=0;i<els.length;i++){var e=els[i],u=e.src||e.href||e.getAttribute('src')||e.getAttribute('data-src')||'';"+
                                "if(u&&(/m3u8|\\.mpd|\\.mp4/i).test(u))return 'MEDIA:'+u;}"+
                                "var txt=(document.body&&document.body.innerText)||'';"+
                                "var m=txt.match(/https?:\\/\\/[^\\s\\\"'<>]+(?:m3u8|mpd|mp4)[^\\s\\\"'<>]*/i);if(m)return 'MEDIA:'+m[0];"+
                                "var links=txt.match(/https?:\\/\\/[^\\s\\\"'<>]+/ig)||[];"+
                                "for(var j=0;j<links.length;j++){if(/embed|player|iframe|kinogram/i.test(links[j]))return 'FOLLOW:'+links[j];}"+
                                "var b=document.querySelector('button,[class*=play],[id*=play]');if(b){try{b.click()}catch(e){}}"+
                                "document.querySelectorAll('video').forEach(function(v){try{v.muted=true;v.play()}catch(e){}});"+
                                "}catch(e){}return '';})()",
                                value->{
                                    try{
                                        if(value!=null&&value.length()>2){
                                            String u=value;
                                            if(u.startsWith("\"")&&u.endsWith("\""))u=u.substring(1,u.length()-1);
                                            u=u.replace("\\/","/").replace("\u0026","&");
                                            if(u.startsWith("MEDIA:"))u=u.substring(6);
                                            if(cinemaStreamMatches(u,cinemaResolverTransport)){
                                                finishCinemaResolve(requestId,u);
                                            }else if(u.startsWith("FOLLOW:")&&followHops<2){
                                                String next=u.substring(7).trim();
                                                if(next.startsWith("http://")||next.startsWith("https://")){
                                                    followHops++;
                                                    try{view.loadUrl(next);}catch(Exception ignored){}
                                                }
                                            }
                                        }
                                    }catch(Exception ignored){}
                                }
                            );
                        }catch(Exception ignored){}
                    }
                });
                resolver.loadUrl(articleUrl);
                cinemaResolverHandler.postDelayed(()->finishCinemaResolve(requestId,""),18000);
            }catch(Exception e){
                finishCinemaResolve(requestId,"");
            }
        });
    }

    private String rememberLazyCinemaNode(Object node){
        if(node==null)return "";
        if(lazyCinemaNodes.size()>480)lazyCinemaNodes.clear();
        String token="lm_"+Long.toString(lazyCinemaNodeSeq.getAndIncrement(),36)+"_"+Integer.toHexString(System.identityHashCode(node));
        lazyCinemaNodes.put(token,node);
        return token;
    }

    private String lazyFolderLabel(Object node){
        if(node==null)return "";
        try{
            java.lang.reflect.Method m=node.getClass().getMethod("OooOo0O");
            Object v=m.invoke(node);
            if(v!=null&&!String.valueOf(v).trim().isEmpty())return String.valueOf(v).trim();
        }catch(Throwable ignored){}
        try{
            java.lang.reflect.Method m=node.getClass().getMethod("OooOooo");
            Object v=m.invoke(node);
            if(v!=null&&!String.valueOf(v).trim().isEmpty())return String.valueOf(v).trim();
        }catch(Throwable ignored){}
        return "";
    }

    private org.json.JSONObject lazyJ30Row(Object node,String path){
        if(node==null)return null;
        try{
            Class<?> c=node.getClass();
            if(!"obf.j30".equals(c.getName()))return null;
            String url="";
            try{
                Object v=c.getMethod("OooOo0o").invoke(node);
                if(v!=null)url=String.valueOf(v).trim().replace("\\/","/");
            }catch(Throwable ignored){}
            if(!(url.startsWith("http://")||url.startsWith("https://")))return null;

            String label=path==null?"":path.trim();
            try{
                Object v=c.getMethod("OooOOoo").invoke(node);
                String x=v==null?"":String.valueOf(v).trim();
                if(!x.isEmpty())label=(label+" "+x).trim();
            }catch(Throwable ignored){}
            String format="";
            try{
                Object v=c.getMethod("getFormat").invoke(node);
                if(v!=null)format=String.valueOf(v).trim();
            }catch(Throwable ignored){}

            org.json.JSONObject row=new org.json.JSONObject();
            row.put("kind","stream");
            row.put("name",label.isEmpty()?"Видео":label);
            row.put("url",url);
            String low=url.toLowerCase(java.util.Locale.US);
            String fmt=!format.isEmpty()?format:
                (low.contains(".m3u8")||low.contains("/hls/")?"HLS":
                 low.contains(".mpd")||low.contains("/dash/")?"DASH":
                 low.contains(".mp4")?"MP4":"AUTO");
            row.put("format",fmt);
            java.util.regex.Matcher qm=java.util.regex.Pattern
                .compile("(2160|1440|1080|720|480|360)")
                .matcher(label+" "+format+" "+url);
            if(qm.find())row.put("quality",qm.group(1));

            try{
                Object headersObj=c.getMethod("OooOOo0").invoke(node);
                if(headersObj!=null){
                    Object mapObj=headersObj.getClass().getMethod("OooO0oo").invoke(headersObj);
                    if(mapObj instanceof java.util.Map){
                        org.json.JSONObject headers=new org.json.JSONObject();
                        for(Object e0:((java.util.Map<?,?>)mapObj).entrySet()){
                            java.util.Map.Entry<?,?> e=(java.util.Map.Entry<?,?>)e0;
                            if(e.getKey()!=null&&e.getValue()!=null){
                                headers.put(String.valueOf(e.getKey()),String.valueOf(e.getValue()));
                            }
                        }
                        if(headers.length()>0)row.put("headers",headers);
                    }
                }
            }catch(Throwable ignored){}
            return row;
        }catch(Throwable ignored){}
        return null;
    }

    private org.json.JSONArray serializeLazyFolderRows(Object folder,String path){
        org.json.JSONArray out=new org.json.JSONArray();
        if(folder==null)return out;
        try{
            Class<?> c=folder.getClass();
            if("obf.j30".equals(c.getName())){
                org.json.JSONObject row=lazyJ30Row(folder,path);
                if(row!=null)out.put(row);
                return out;
            }
            if(!"obf.k30".equals(c.getName()))return out;
            int count=0;
            try{count=((Number)c.getMethod("Oooo000").invoke(folder)).intValue();}catch(Throwable ignored){}
            java.lang.reflect.Method itemMethod=c.getMethod("OooOOO",int.class);
            for(int i=0;i<count&&i<160;i++){
                Object child=null;
                try{child=itemMethod.invoke(folder,i);}catch(Throwable ignored){}
                if(child==null)continue;
                String cn=child.getClass().getName();
                if("obf.j30".equals(cn)){
                    org.json.JSONObject row=lazyJ30Row(child,path);
                    if(row!=null)out.put(row);
                }else if("obf.k30".equals(cn)){
                    String label=lazyFolderLabel(child);
                    org.json.JSONObject row=new org.json.JSONObject();
                    row.put("kind","folder");
                    row.put("name",label.isEmpty()?"Видео":label);
                    row.put("token",rememberLazyCinemaNode(child));
                    int childCount=0;
                    try{childCount=((Number)child.getClass().getMethod("Oooo000").invoke(child)).intValue();}catch(Throwable ignored){}
                    row.put("count",childCount);
                    try{row.put("expandable",child.getClass().getMethod("OooOoo").invoke(child)!=null);}catch(Throwable ignored){}
                    out.put(row);
                }
            }
        }catch(Throwable e){
            Log.w("AbajCinema","serialize LazyMedia folder failed "+e.getClass().getSimpleName());
        }
        return out;
    }

    private synchronized org.json.JSONArray expandLazyCinemaFolder(String token){
        if(BuildConfig.STANDALONE_BUILD)return new org.json.JSONArray();
        Object folder=lazyCinemaNodes.get(token==null?"":token);
        if(folder==null)return new org.json.JSONArray();
        try{
            Class<?> c=folder.getClass();
            if(!"obf.k30".equals(c.getName()))return serializeLazyFolderRows(folder,"");
            int count=((Number)c.getMethod("Oooo000").invoke(folder)).intValue();
            if(count<=0){
                Object parser=c.getMethod("OooOoo").invoke(folder);
                if(parser!=null){
                    java.lang.reflect.Method parse=parser.getClass().getMethod("OooO00o",c);
                    parse.setAccessible(true);
                    Object expanded=parse.invoke(parser,folder);
                    if(expanded!=null){
                        int ec=0;
                        try{ec=((Number)expanded.getClass().getMethod("Oooo000").invoke(expanded)).intValue();}catch(Throwable ignored){}
                        if(ec>0)c.getMethod("OooO0oO",c).invoke(folder,expanded);
                    }
                }
            }
            return serializeLazyFolderRows(folder,lazyFolderLabel(folder));
        }catch(Throwable e){
            Log.w("AbajCinema","LazyMedia folder expand failed "+e.getClass().getSimpleName()+" "+String.valueOf(e.getMessage()));
            return new org.json.JSONArray();
        }
    }

    private org.json.JSONArray resolveLazyArticleVideoTree(Object articleObj,ClassLoader cl){
        org.json.JSONArray empty=new org.json.JSONArray();
        if(articleObj==null||cl==null)return empty;
        final java.util.List<Object> candidates=
            java.util.Collections.synchronizedList(new java.util.ArrayList<Object>());
        final java.util.concurrent.atomic.AtomicReference<Object> preferredVideo=
            new java.util.concurrent.atomic.AtomicReference<>();
        try{
            Class<?> callbackClass=Class.forName(
                "com.lazycatsoftware.lazymediadeluxe.models.service.OooO00o$OooO00o",true,cl
            );
            java.util.concurrent.CountDownLatch baseDone=new java.util.concurrent.CountDownLatch(1);
            Object callback=java.lang.reflect.Proxy.newProxyInstance(
                cl,new Class<?>[]{callbackClass},(proxy,method,args)->{
                    String n=method.getName();
                    if("OooO0o0".equals(n)||"OooO0o".equals(n))baseDone.countDown();
                    if("OooO0Oo".equals(n)&&args!=null&&args.length>=2&&args[1]!=null){
                        Object tree=args[1];
                        candidates.add(tree);
                        try{
                            Object typeObj=args[0];
                            String type=typeObj==null?"":String.valueOf(typeObj);
                            if(typeObj instanceof java.lang.Enum){
                                type=((java.lang.Enum<?>)typeObj).name()+" "+type;
                            }
                            if(type.toLowerCase(java.util.Locale.US).contains("video")){
                                preferredVideo.compareAndSet(null,tree);
                            }
                        }catch(Throwable ignored){}
                    }
                    return null;
                }
            );

            java.lang.reflect.Method taskParse=null;
            for(java.lang.reflect.Method m:articleObj.getClass().getMethods()){
                Class<?>[] pt=m.getParameterTypes();
                if("taskParse".equals(m.getName())&&pt.length==1&&pt[0].isAssignableFrom(callbackClass)){
                    taskParse=m; break;
                }
            }
            if(taskParse==null)return empty;
            taskParse.setAccessible(true);
            taskParse.invoke(articleObj,callback);
            try{baseDone.await(10,java.util.concurrent.TimeUnit.SECONDS);}catch(InterruptedException ignored){}

            try{
                Class<?> v41=Class.forName("obf.v41",true,cl);
                Object[] types=(Object[])v41.getMethod("values").invoke(null);
                java.lang.reflect.Method detect=null;
                for(java.lang.reflect.Method m:articleObj.getClass().getMethods()){
                    Class<?>[] pt=m.getParameterTypes();
                    if("detectContent".equals(m.getName())&&pt.length==1&&pt[0]==v41){
                        detect=m; break;
                    }
                }
                if(detect!=null&&types!=null){
                    detect.setAccessible(true);
                    for(Object type:types){
                        try{detect.invoke(articleObj,type);}catch(Throwable ignored){}
                    }
                    // Providers dispatch content callbacks asynchronously. Do not wait
                    // for a literal "video" enum name; give every returned tree time to arrive.
                    try{Thread.sleep(2200L);}catch(InterruptedException ignored){}
                }
            }catch(Throwable e){
                Log.w("AbajCinema","LazyMedia content detection failed: "+
                    e.getClass().getSimpleName()+" "+String.valueOf(e.getMessage()));
            }

            java.util.ArrayList<Object> ordered=new java.util.ArrayList<>();
            Object preferred=preferredVideo.get();
            if(preferred!=null)ordered.add(preferred);
            synchronized(candidates){
                for(Object c:candidates){
                    if(c!=null&&c!=preferred)ordered.add(c);
                }
            }

            org.json.JSONArray best=new org.json.JSONArray();
            for(Object tree:ordered){
                if(tree==null)continue;

                // Keep LazyMedia's folder structure when available (series / seasons).
                org.json.JSONArray rows=serializeLazyFolderRows(tree,"");
                if(rows!=null&&rows.length()>0){
                    if(rows.length()>best.length())best=rows;
                    boolean hasStream=false;
                    for(int i=0;i<rows.length();i++){
                        org.json.JSONObject row=rows.optJSONObject(i);
                        if(row!=null&&!row.optString("url","").trim().isEmpty()){
                            hasStream=true; break;
                        }
                    }
                    if(hasStream){
                        Log.i("AbajCinema","video tree direct rows="+rows.length());
                        break;
                    }
                }

                // Some providers wrap j30/URLs inside non-k30 objects. Walk the
                // complete object graph and expand LazyMedia folders recursively.
                org.json.JSONArray deep=new org.json.JSONArray();
                collectLazyMediaUrls(
                    tree,"",0,new java.util.HashSet<Integer>(),deep
                );
                if(deep.length()>best.length())best=deep;
                if(deep.length()>0){
                    Log.i("AbajCinema","video tree deep rows="+deep.length());
                    break;
                }
            }

            try{articleObj.getClass().getMethod("stopAllTasks").invoke(articleObj);}catch(Throwable ignored){}
            Log.i("AbajCinema","video tree candidates="+ordered.size()+" rows="+best.length());
            return best;
        }catch(Throwable e){
            Log.w("AbajCinema","LazyMedia video tree failed "+
                e.getClass().getSimpleName()+" "+String.valueOf(e.getMessage()));
            return empty;
        }
    }

    private void collectLazyMediaUrls(Object node,String path,int depth,java.util.Set<Integer> seen,org.json.JSONArray out){
        if(node==null||depth>7||out==null||out.length()>=120)return;
        try{
            if(node instanceof String){
                String u=((String)node).trim().replace("\\/","/");
                String low=u.toLowerCase();
                if((low.startsWith("http://")||low.startsWith("https://"))&&
                   (low.contains(".mp4")||low.contains(".m3u8")||low.contains(".mpd")||
                    low.contains("/hls/")||low.contains("/dash/"))){
                    org.json.JSONObject row=new org.json.JSONObject();
                    row.put("name",path==null||path.trim().isEmpty()?"Видео":path.trim());
                    row.put("url",u);
                    String format=low.contains(".m3u8")||low.contains("/hls/")?"HLS":
                                  low.contains(".mpd")||low.contains("/dash/")?"DASH":
                                  low.contains(".mp4")?"MP4":"AUTO";
                    row.put("format",format);
                    java.util.regex.Matcher qm=java.util.regex.Pattern.compile("(2160|1440|1080|720|480|360)").matcher((path+" "+u));
                    if(qm.find())row.put("quality",qm.group(1));
                    out.put(row);
                }
                return;
            }
            if(node instanceof Number||node instanceof Boolean||node.getClass().isEnum())return;
            int identity=System.identityHashCode(node);
            if(seen.contains(identity))return;
            seen.add(identity);

            if(node instanceof java.util.Map){
                for(Object e0:((java.util.Map<?,?>)node).entrySet()){
                    java.util.Map.Entry<?,?> e=(java.util.Map.Entry<?,?>)e0;
                    String p=(path==null?"":path)+" "+String.valueOf(e.getKey());
                    collectLazyMediaUrls(e.getValue(),p,depth+1,seen,out);
                }
                return;
            }
            if(node instanceof java.util.List){
                java.util.List<?> list=(java.util.List<?>)node;
                int lim=Math.min(list.size(),120);
                for(int i=0;i<lim;i++)collectLazyMediaUrls(list.get(i),path,depth+1,seen,out);
                return;
            }
            Class<?> c=node.getClass();

            if("obf.k30".equals(c.getName())){
                String folderPath=path==null?"":path.trim();
                try{
                    java.lang.reflect.Method labelMethod=c.getMethod("OooOo0O");
                    Object lv=labelMethod.invoke(node);
                    String label=lv==null?"":String.valueOf(lv).trim();
                    if(!label.isEmpty()&&!folderPath.toLowerCase(java.util.Locale.US).contains(label.toLowerCase(java.util.Locale.US))){
                        folderPath=(folderPath+" "+label).trim();
                    }
                }catch(Throwable ignored){}
                try{
                    java.lang.reflect.Method parserGetter=c.getMethod("OooOoo");
                    Object parser=parserGetter.invoke(node);
                    if(parser!=null){
                        java.lang.reflect.Method parseFolder=parser.getClass().getMethod("OooO00o",c);
                        parseFolder.setAccessible(true);
                        Object expanded=parseFolder.invoke(parser,node);
                        if(expanded!=null&&expanded!=node){
                            collectLazyMediaUrls(expanded,folderPath,depth+1,seen,out);
                        }
                    }
                }catch(Throwable e){
                    Log.d("AbajCinema","LazyMedia folder parse skipped: "+e.getClass().getSimpleName());
                }
                path=folderPath;
            }

            if("obf.j30".equals(c.getName())){
                try{
                    org.json.JSONObject row=lazyJ30Row(node,path);
                    if(row!=null)out.put(row);
                }catch(Throwable ignored){}
            }
            while(c!=null&&c!=Object.class){
                for(java.lang.reflect.Field fld:c.getDeclaredFields()){
                    try{
                        if(java.lang.reflect.Modifier.isStatic(fld.getModifiers()))continue;
                        fld.setAccessible(true);
                        Object v=fld.get(node);
                        if(v==null)continue;
                        String next=path;
                        if(v instanceof String){
                            String sv=((String)v).trim();
                            if(!sv.isEmpty()&&!sv.startsWith("http://")&&!sv.startsWith("https://")&&sv.length()<120){
                                String n=fld.getName();
                                if(n.contains("Ooo")||n.startsWith("m")){
                                    if(sv.matches(".*[A-Za-zА-Яа-я0-9].*")) next=((path==null?"":path)+" "+sv).trim();
                                }
                            }
                        }
                        String cn=v.getClass().getName();
                        if(v instanceof String||v instanceof java.util.List||v instanceof java.util.Map||
                           cn.startsWith("obf.")||cn.startsWith("com.lazycatsoftware.")){
                            collectLazyMediaUrls(v,next,depth+1,seen,out);
                        }
                    }catch(Throwable ignored){}
                }
                c=c.getSuperclass();
            }
        }catch(Throwable ignored){}
    }

    private synchronized void ensureLazyMediaRuntime(Context lazy,ClassLoader cl){
        if(lazy==null||cl==null)return;
        try{
            Class<?> baseAppClass=Class.forName(
                "com.lazycatsoftware.lazymediadeluxe.BaseApplication",true,cl
            );
            java.lang.reflect.Field singleton=baseAppClass.getDeclaredField("OooO0oO");
            singleton.setAccessible(true);

            Object current=singleton.get(null);
            if(current!=null){
                try{
                    java.lang.reflect.Method contextMethod=baseAppClass.getMethod("OooO0Oo");
                    Object verified=contextMethod.invoke(null);
                    if(verified instanceof Context){
                        Log.d("AbajCinema","LazyMedia runtime reused");
                        return;
                    }
                }catch(Throwable ignored){}
                try{singleton.set(null,null);}catch(Throwable ignored){}
            }

            final Context packageContext=lazy;
            final Context appContext=MainActivity.this.getApplicationContext();
            ContextWrapper isolatedContext=new ContextWrapper(packageContext){
                private String lmName(String name){
                    String n=name==null?"default":name.replaceAll("[^A-Za-z0-9_.-]","_");
                    return "lazymedia_"+n;
                }
                private java.io.File lmDir(java.io.File parent,String child){
                    java.io.File d=new java.io.File(parent,child);
                    if(!d.exists())d.mkdirs();
                    return d;
                }
                @Override public Context getApplicationContext(){return this;}
                @Override public android.content.SharedPreferences getSharedPreferences(String name,int mode){
                    return appContext.getSharedPreferences(lmName(name),mode);
                }
                @Override public java.io.File getDatabasePath(String name){
                    return appContext.getDatabasePath(lmName(name));
                }
                @Override public android.database.sqlite.SQLiteDatabase openOrCreateDatabase(
                    String name,int mode,android.database.sqlite.SQLiteDatabase.CursorFactory factory){
                    return appContext.openOrCreateDatabase(lmName(name),mode,factory);
                }
                @Override public android.database.sqlite.SQLiteDatabase openOrCreateDatabase(
                    String name,int mode,android.database.sqlite.SQLiteDatabase.CursorFactory factory,
                    android.database.DatabaseErrorHandler errorHandler){
                    return appContext.openOrCreateDatabase(lmName(name),mode,factory,errorHandler);
                }
                @Override public boolean deleteDatabase(String name){
                    return appContext.deleteDatabase(lmName(name));
                }
                @Override public java.io.File getFilesDir(){
                    return lmDir(appContext.getFilesDir(),"lazymedia");
                }
                @Override public java.io.File getCacheDir(){
                    return lmDir(appContext.getCacheDir(),"lazymedia");
                }
                @Override public java.io.File getNoBackupFilesDir(){
                    return lmDir(appContext.getNoBackupFilesDir(),"lazymedia");
                }
                @Override public java.io.File getCodeCacheDir(){
                    return lmDir(appContext.getCodeCacheDir(),"lazymedia");
                }
            };

            Object app=baseAppClass.getDeclaredConstructor().newInstance();
            java.lang.reflect.Method attach=ContextWrapper.class.getDeclaredMethod(
                "attachBaseContext",Context.class
            );
            attach.setAccessible(true);
            attach.invoke(app,isolatedContext);

            singleton.set(null,app);

            try{
                java.lang.reflect.Method onCreate=baseAppClass.getMethod("onCreate");
                onCreate.invoke(app);
            }catch(Throwable ignored){}

            java.lang.reflect.Method contextMethod=baseAppClass.getMethod("OooO0Oo");
            Object verified=contextMethod.invoke(null);
            if(!(verified instanceof Context)){
                throw new IllegalStateException("LazyMedia context verification failed");
            }
            Log.i("AbajCinema","LazyMedia runtime context attached and verified");
        }catch(Throwable e){
            Throwable root=e;
            if(e instanceof java.lang.reflect.InvocationTargetException){
                Throwable t=((java.lang.reflect.InvocationTargetException)e).getTargetException();
                if(t!=null)root=t;
            }
            Log.w("AbajCinema","LazyMedia runtime attach failed "+
                root.getClass().getName()+" "+String.valueOf(root.getMessage()));
        }
    }

    private void setLazyModelString(Object model,String method,String value){
        try{
            java.lang.reflect.Method m=model.getClass().getMethod(method,String.class);
            m.invoke(model,value==null?"":value);
        }catch(Throwable ignored){}
    }

    private org.json.JSONArray resolveLazyArticleOptions(Object articleObj,ClassLoader cl){
        org.json.JSONArray out=new org.json.JSONArray();
        if(articleObj==null||cl==null)return out;
        try{
            Class<?> callbackClass=Class.forName(
                "com.lazycatsoftware.lazymediadeluxe.models.service.OooO00o$OooO00o",true,cl
            );
            java.util.concurrent.CountDownLatch baseDone=new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch contentDone=new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.atomic.AtomicInteger pendingContentCallbacks=new java.util.concurrent.atomic.AtomicInteger(0);
            java.util.concurrent.atomic.AtomicBoolean explicitContentPhase=new java.util.concurrent.atomic.AtomicBoolean(false);
            Object callback=java.lang.reflect.Proxy.newProxyInstance(
                cl,
                new Class<?>[]{callbackClass},
                (proxy,method,args)->{
                    try{
                        if(args!=null){
                            for(Object arg:args){
                                if(arg!=null){
                                    synchronized(out){
                                        collectLazyMediaUrls(
                                            arg,method.getName(),0,
                                            new java.util.HashSet<Integer>(),out
                                        );
                                    }
                                }
                            }
                        }
                    }catch(Throwable ignored){}
                    String n=method.getName();
                    if("OooO0o0".equals(n)||"OooO0o".equals(n)){
                        baseDone.countDown();
                    }
                    if("OooO0Oo".equals(n)&&explicitContentPhase.get()){
                        if(pendingContentCallbacks.get()>0&&
                           pendingContentCallbacks.decrementAndGet()<=0){
                            contentDone.countDown();
                        }
                    }
                    return null;
                }
            );

            java.lang.reflect.Method taskParse=null;
            for(java.lang.reflect.Method m:articleObj.getClass().getMethods()){
                Class<?>[] pt=m.getParameterTypes();
                if("taskParse".equals(m.getName())&&pt.length==1&&
                   pt[0].isAssignableFrom(callbackClass)){
                    taskParse=m;
                    break;
                }
            }
            if(taskParse!=null){
                taskParse.setAccessible(true);
                taskParse.invoke(articleObj,callback);
                try{baseDone.await(12,java.util.concurrent.TimeUnit.SECONDS);}catch(InterruptedException ignored){}

                try{
                    Class<?> contentTypeClass=Class.forName("obf.v41",true,cl);
                    Object[] contentTypes=(Object[])contentTypeClass.getMethod("values").invoke(null);
                    java.lang.reflect.Method detectContent=null;
                    for(java.lang.reflect.Method m:articleObj.getClass().getMethods()){
                        Class<?>[] pt=m.getParameterTypes();
                        if("detectContent".equals(m.getName())&&pt.length==1&&pt[0]==contentTypeClass){
                            detectContent=m;
                            break;
                        }
                    }
                    if(detectContent!=null&&contentTypes!=null&&contentTypes.length>0){
                        detectContent.setAccessible(true);
                        pendingContentCallbacks.set(contentTypes.length);
                        explicitContentPhase.set(true);
                        for(Object contentType:contentTypes){
                            try{
                                detectContent.invoke(articleObj,contentType);
                            }catch(Throwable ignored){
                                if(pendingContentCallbacks.decrementAndGet()<=0)contentDone.countDown();
                            }
                        }
                        try{contentDone.await(12,java.util.concurrent.TimeUnit.SECONDS);}catch(InterruptedException ignored){}
                    }
                }catch(Throwable e){
                    Log.w("AbajCinema","LazyMedia content detection failed: "+
                        e.getClass().getSimpleName()+" "+String.valueOf(e.getMessage()));
                }
            }

            try{
                java.lang.reflect.Method stop=articleObj.getClass().getMethod("stopAllTasks");
                stop.invoke(articleObj);
            }catch(Throwable ignored){}
        }catch(Throwable e){
            Log.w("AbajCinema","LazyMedia task parse failed: "+
                e.getClass().getSimpleName()+" "+String.valueOf(e.getMessage()));
        }
        return out;
    }

    private Object resolveLazyProviderServer(Class<?> bv,Object[] servers,String source){
        if(servers==null||source==null)return null;
        String wanted=source.trim();
        if(wanted.isEmpty())return null;
        try{
            int ordinal=Integer.parseInt(wanted);
            if(ordinal>=0&&ordinal<servers.length)return servers[ordinal];
        }catch(Throwable ignored){}
        for(int i=0;i<servers.length;i++){
            Object server=servers[i];
            if(server==null)continue;
            try{
                if(server instanceof java.lang.Enum){
                    java.lang.Enum<?> e=(java.lang.Enum<?>)server;
                    if(wanted.equalsIgnoreCase(e.name())||wanted.equals(String.valueOf(e.ordinal())))return server;
                }
            }catch(Throwable ignored){}
            try{
                if(wanted.equals(String.valueOf(server)))return server;
            }catch(Throwable ignored){}
            try{
                if(wanted.equals(String.valueOf(server.hashCode())))return server;
            }catch(Throwable ignored){}
            for(String methodName:new String[]{"OooO0OO","OooO0Oo","OooO0oO","OooO0oo"}){
                try{
                    java.lang.reflect.Method m=bv.getDeclaredMethod(methodName);
                    if(m.getParameterTypes().length!=0)continue;
                    m.setAccessible(true);
                    Object value=m.invoke(server);
                    if(value!=null&&wanted.equalsIgnoreCase(String.valueOf(value).trim()))return server;
                }catch(Throwable ignored){}
            }
        }
        return null;
    }

    private synchronized org.json.JSONArray lazyProviderReflectOptions(String rawIntent,String provider){
        if(BuildConfig.STANDALONE_BUILD)return new org.json.JSONArray();
        org.json.JSONArray out=new org.json.JSONArray();
        try{
            String source=cinemaSourceId(rawIntent);
            if(source.isEmpty())return out;
            Context lazy=createPackageContext(
                "com.lazycatsoftware.lmd",
                Context.CONTEXT_INCLUDE_CODE|Context.CONTEXT_IGNORE_SECURITY
            );
            ClassLoader cl=lazy.getClassLoader();

            ensureLazyMediaRuntime(lazy,cl);
            Class<?> bv=Class.forName("obf.bv",true,cl);
            Object[] servers=(Object[])bv.getMethod("values").invoke(null);
            Object server=resolveLazyProviderServer(bv,servers,source);
            if(server==null){
                Log.w("AbajCinema","unknown LazyMedia provider source="+source);
                return out;
            }
            try{
                String serverName=server instanceof java.lang.Enum
                    ?((java.lang.Enum<?>)server).name():String.valueOf(server);
                Log.i("AbajCinema","provider source="+source+" resolved="+serverName+
                    " hash="+server.hashCode());
            }catch(Throwable ignored){}

            Class<?> modelClass=Class.forName(
                "com.lazycatsoftware.lazymediadeluxe.models.service.OooO0O0",true,cl
            );
            Object model=modelClass.getDeclaredConstructor().newInstance();

            try{
                java.lang.reflect.Field f=modelClass.getDeclaredField("mIdServer");
                f.setAccessible(true);
                f.set(model,server);
            }catch(Throwable ignored){}

            String article=decodeCinemaIntentPart(rawIntent,1);
            String title=decodeCinemaIntentPart(rawIntent,2);
            String thumb=decodeCinemaIntentPart(rawIntent,4);
            setLazyModelString(model,"setID",article);
            setLazyModelString(model,"setArticleUrl",article);
            if(provider!=null&&"ZONA".equals(provider.trim().toUpperCase(java.util.Locale.US))){
                setLazyModelString(model,"setContentUrl",cinemaArticleUrl(rawIntent,"ZONA"));
            }
            setLazyModelString(model,"setTitle",title);
            setLazyModelString(model,"setThumbUrl",thumb);

            java.util.LinkedHashSet<String> providerKeys=new java.util.LinkedHashSet<>();
            String requested=provider==null?"":provider.trim().toUpperCase(java.util.Locale.US);
            if(!requested.isEmpty())providerKeys.add(requested);
            try{
                if(server instanceof java.lang.Enum){
                    providerKeys.add(((java.lang.Enum<?>)server).name());
                }
            }catch(Throwable ignored){}
            try{providerKeys.add(String.valueOf(server));}catch(Throwable ignored){}
            for(String methodName:new String[]{"OooO0OO","OooO0Oo","OooO0oO"}){
                try{
                    java.lang.reflect.Method m=bv.getDeclaredMethod(methodName);
                    m.setAccessible(true);
                    Object value=m.invoke(server);
                    if(value!=null)providerKeys.add(String.valueOf(value));
                }catch(Throwable ignored){}
            }

            java.util.LinkedHashSet<String> classNames=new java.util.LinkedHashSet<>();
            String contentPkg="com.lazycatsoftware.mediaservices.content.";
            if("FILMIX".equals(requested))classNames.add(contentPkg+"FILMIX_Article");
            else if("HDREZKA".equals(requested))classNames.add(contentPkg+"HDREZKA_Article");
            else if("KINODB".equals(requested))classNames.add(contentPkg+"KINODB_Article");
            else if("ZETFLIX".equals(requested))classNames.add(contentPkg+"ZETFLIX_Article");
            else if("SEASONVAR".equals(requested))classNames.add(contentPkg+"SEASONVAR_Article");
            else if("ZONA".equals(requested))classNames.add(contentPkg+"ZONA_Article");
            else if("ZOMBIE".equals(requested))classNames.add(contentPkg+"ZOMBIE_Article");
            else if("OCTOPUS".equals(requested))classNames.add(contentPkg+"OCTOPUS_Article");
            else if("ANILIBRIA(V1)".equals(requested)||"ANILIBRIA_V1".equals(requested))classNames.add(contentPkg+"ANILIBRIA_V1_Article");
            else if("ANILIBRIA(V3)".equals(requested)||"ANILIBRIA_V3".equals(requested))classNames.add(contentPkg+"ANILIBRIA_V3_Article");
            for(String key:providerKeys){
                String normalized=(key==null?"":key)
                    .trim()
                    .toUpperCase(java.util.Locale.US)
                    .replaceAll("[^A-Z0-9]+","_")
                    .replaceAll("^_+|_+$","");
                if(normalized.isEmpty())continue;
                classNames.add("com.lazycatsoftware.mediaservices.content."+normalized+"_Article");
                if(normalized.endsWith("_OLD")){
                    classNames.add("com.lazycatsoftware.mediaservices.content."+
                        normalized.substring(0,normalized.length()-4)+"_Article");
                }
            }

            Throwable lastError=null;
            String usedClass="";
            for(String className:classNames){
                try{
                    Class<?> articleClass=Class.forName(className,true,cl);
                    java.lang.reflect.Constructor<?> ctor=null;
                    for(java.lang.reflect.Constructor<?> c:articleClass.getDeclaredConstructors()){
                        Class<?>[] pt=c.getParameterTypes();
                        if(pt.length==1&&pt[0].isAssignableFrom(modelClass)){
                            ctor=c;
                            break;
                        }
                    }
                    if(ctor==null)continue;
                    ctor.setAccessible(true);
                    Object articleObj=ctor.newInstance(model);
                    usedClass=className;
                    Log.i("AbajCinema","parser instantiated: "+requested+" class="+className+
                        " article="+article+" title="+title);

                    org.json.JSONArray candidate;
                    if("ZONA".equals(requested)){
                        candidate=new org.json.JSONArray();
                        try{
                            java.lang.reflect.Method getEpisode=articleObj.getClass().getDeclaredMethod("getEpisode",String.class);
                            getEpisode.setAccessible(true);
                            Object root=getEpisode.invoke(articleObj,article);
                            candidate=serializeLazyFolderRows(root,"ZONA");
                            Log.i("AbajCinema","ZONA direct getEpisode rows="+candidate.length()+" id="+article);
                        }catch(Throwable zonaDirectError){
                            Log.w("AbajCinema","ZONA direct getEpisode failed "+
                                zonaDirectError.getClass().getSimpleName()+" "+String.valueOf(zonaDirectError.getMessage()));
                            candidate=resolveLazyArticleVideoTree(articleObj,cl);
                        }
                    }else{
                        candidate=resolveLazyArticleVideoTree(articleObj,cl);
                    }
                    Log.i("AbajCinema","parser result: "+requested+" class="+className+
                        " rows="+candidate.length());
                    if(candidate.length()>0){
                        for(int i=0;i<candidate.length();i++)out.put(candidate.opt(i));
                        usedClass=className;
                        break;
                    }
                }catch(Throwable e){
                    if(e instanceof java.lang.reflect.InvocationTargetException){
                        Throwable t=((java.lang.reflect.InvocationTargetException)e).getTargetException();
                        lastError=t!=null?t:e;
                    }else lastError=e;
                    Log.w("AbajCinema","parser failed: "+requested+" class="+className+" "+
                        lastError.getClass().getSimpleName()+" "+String.valueOf(lastError.getMessage()));
                }
            }

            java.util.HashSet<String> seenKeys=new java.util.HashSet<>();
            org.json.JSONArray dedup=new org.json.JSONArray();
            for(int i=0;i<out.length();i++){
                org.json.JSONObject row=out.optJSONObject(i);
                if(row==null)continue;
                String kind=row.optString("kind","stream");
                String key;
                if("folder".equalsIgnoreCase(kind)){
                    String token=row.optString("token","");
                    if(token.isEmpty())continue;
                    key="folder:"+token;
                }else{
                    String u=row.optString("url","");
                    if(u.isEmpty())continue;
                    key="stream:"+u;
                }
                if(seenKeys.contains(key))continue;
                seenKeys.add(key);
                dedup.put(row);
            }
            Log.i("AbajCinema",requested+" reflected rows="+dedup.length()+
                " source="+source+" parser="+usedClass);
            if(dedup.length()==0&&lastError!=null){
                Log.w("AbajCinema","provider reflection empty: "+requested+" "+
                    lastError.getClass().getSimpleName()+" "+String.valueOf(lastError.getMessage()));
            }
            return dedup;
        }catch(Throwable e){
            Log.w("AbajCinema","provider reflection failed: "+provider+" "+
                e.getClass().getSimpleName()+" "+String.valueOf(e.getMessage()));
            return out;
        }
    }

    private String lazyDetailField(Object details,String fieldName){
        if(details==null||fieldName==null)return "";
        Class<?> c=details.getClass();
        while(c!=null&&c!=Object.class){
            try{
                java.lang.reflect.Field f=c.getDeclaredField(fieldName);
                f.setAccessible(true);
                Object v=f.get(details);
                return v==null?"":String.valueOf(v).trim();
            }catch(Throwable ignored){}
            c=c.getSuperclass();
        }
        return "";
    }

    private synchronized org.json.JSONObject lazyArticleReflectDetails(String rawIntent,String provider){
        if(BuildConfig.STANDALONE_BUILD)return new org.json.JSONObject();
        org.json.JSONObject out=new org.json.JSONObject();
        try{
            String source=cinemaSourceId(rawIntent);
            if(source.isEmpty())return out;
            Context lazy=createPackageContext(
                "com.lazycatsoftware.lmd",
                Context.CONTEXT_INCLUDE_CODE|Context.CONTEXT_IGNORE_SECURITY
            );
            ClassLoader cl=lazy.getClassLoader();
            ensureLazyMediaRuntime(lazy,cl);
            Class<?> bv=Class.forName("obf.bv",true,cl);
            Object[] servers=(Object[])bv.getMethod("values").invoke(null);
            Object server=resolveLazyProviderServer(bv,servers,source);
            if(server==null){
                Log.w("AbajCinema","unknown LazyMedia provider source="+source);
                return out;
            }

            Class<?> modelClass=Class.forName(
                "com.lazycatsoftware.lazymediadeluxe.models.service.OooO0O0",true,cl
            );
            Object model=modelClass.getDeclaredConstructor().newInstance();
            try{
                java.lang.reflect.Field f=modelClass.getDeclaredField("mIdServer");
                f.setAccessible(true);
                f.set(model,server);
            }catch(Throwable ignored){}

            String article=decodeCinemaIntentPart(rawIntent,1);
            String title=decodeCinemaIntentPart(rawIntent,2);
            String thumb=decodeCinemaIntentPart(rawIntent,4);
            setLazyModelString(model,"setID",article);
            setLazyModelString(model,"setArticleUrl",article);
            setLazyModelString(model,"setTitle",title);
            setLazyModelString(model,"setThumbUrl",thumb);
            try{out.put("title",title);}catch(Throwable ignored){}
            try{out.put("poster",thumb);}catch(Throwable ignored){}

            java.util.LinkedHashSet<String> providerKeys=new java.util.LinkedHashSet<>();
            String requested=provider==null?"":provider.trim().toUpperCase(java.util.Locale.US);
            if(!requested.isEmpty())providerKeys.add(requested);
            try{
                if(server instanceof java.lang.Enum)providerKeys.add(((java.lang.Enum<?>)server).name());
            }catch(Throwable ignored){}
            try{providerKeys.add(String.valueOf(server));}catch(Throwable ignored){}
            for(String methodName:new String[]{"OooO0OO","OooO0Oo","OooO0oO"}){
                try{
                    java.lang.reflect.Method m=bv.getDeclaredMethod(methodName);
                    m.setAccessible(true);
                    Object value=m.invoke(server);
                    if(value!=null)providerKeys.add(String.valueOf(value));
                }catch(Throwable ignored){}
            }

            java.util.LinkedHashSet<String> classNames=new java.util.LinkedHashSet<>();
            String contentPkg="com.lazycatsoftware.mediaservices.content.";
            if("FILMIX".equals(requested))classNames.add(contentPkg+"FILMIX_Article");
            else if("HDREZKA".equals(requested))classNames.add(contentPkg+"HDREZKA_Article");
            else if("KINODB".equals(requested))classNames.add(contentPkg+"KINODB_Article");
            else if("ZETFLIX".equals(requested))classNames.add(contentPkg+"ZETFLIX_Article");
            else if("SEASONVAR".equals(requested))classNames.add(contentPkg+"SEASONVAR_Article");
            else if("ZONA".equals(requested))classNames.add(contentPkg+"ZONA_Article");
            else if("ZOMBIE".equals(requested))classNames.add(contentPkg+"ZOMBIE_Article");
            else if("OCTOPUS".equals(requested))classNames.add(contentPkg+"OCTOPUS_Article");
            else if("ANILIBRIA(V1)".equals(requested)||"ANILIBRIA_V1".equals(requested))classNames.add(contentPkg+"ANILIBRIA_V1_Article");
            else if("ANILIBRIA(V3)".equals(requested)||"ANILIBRIA_V3".equals(requested))classNames.add(contentPkg+"ANILIBRIA_V3_Article");
            for(String key:providerKeys){
                String normalized=(key==null?"":key)
                    .trim().toUpperCase(java.util.Locale.US)
                    .replaceAll("[^A-Z0-9]+","_")
                    .replaceAll("^_+|_+$","");
                if(normalized.isEmpty())continue;
                classNames.add("com.lazycatsoftware.mediaservices.content."+normalized+"_Article");
                if(normalized.endsWith("_OLD")){
                    classNames.add("com.lazycatsoftware.mediaservices.content."+
                        normalized.substring(0,normalized.length()-4)+"_Article");
                }
            }

            for(String className:classNames){
                try{
                    Class<?> articleClass=Class.forName(className,true,cl);
                    java.lang.reflect.Constructor<?> ctor=null;
                    for(java.lang.reflect.Constructor<?> c:articleClass.getDeclaredConstructors()){
                        Class<?>[] pt=c.getParameterTypes();
                        if(pt.length==1&&pt[0].isAssignableFrom(modelClass)){ctor=c;break;}
                    }
                    if(ctor==null)continue;
                    ctor.setAccessible(true);
                    Object articleObj=ctor.newInstance(model);

                    java.lang.reflect.Method parse=null;
                    for(java.lang.reflect.Method m:articleClass.getMethods()){
                        if("parseCustom".equals(m.getName())&&m.getParameterTypes().length==0){
                            parse=m;break;
                        }
                    }
                    if(parse==null)continue;
                    parse.setAccessible(true);
                    Object details=parse.invoke(articleObj);
                    if(details==null)continue;

                    String[][] mapped=new String[][]{
                        {"title","OooO0oO"},
                        {"description","OooO"},
                        {"year","OooOO0o"},
                        {"imdb","OooOOoo"},
                        {"kp","OooOo00"},
                        {"director","OooOOO0"},
                        {"producer","OooOOO"},
                        {"scenario","OooOOOO"},
                        {"actors","OooOOOo"}
                    };
                    for(String[] pair:mapped){
                        String v=lazyDetailField(details,pair[1]);
                        if(!v.isEmpty())out.put(pair[0],v);
                    }

                    for(String rawField:new String[]{
                        "OooOO0","OooOO0O","OooOOo0","OooOOo",
                        "OooO0oo","OooOo0","OooOo0O"
                    }){
                        String v=lazyDetailField(details,rawField);
                        if(!v.isEmpty())out.put("raw_"+rawField,v);
                    }
                    out.put("provider",requested);
                    out.put("parser",className);
                    break;
                }catch(Throwable e){
                    Throwable root=e;
                    if(e instanceof java.lang.reflect.InvocationTargetException){
                        Throwable t=((java.lang.reflect.InvocationTargetException)e).getTargetException();
                        if(t!=null)root=t;
                    }
                    Log.w("AbajCinema","details parser "+className+" "+
                        root.getClass().getName()+" "+String.valueOf(root.getMessage()),root);
                }
            }
        }catch(Throwable e){
            Log.w("AbajCinema","details reflection failed: "+
                e.getClass().getSimpleName()+" "+String.valueOf(e.getMessage()));
        }
        return out;
    }

    private synchronized org.json.JSONArray lazyFilmixReflectOptions(String rawIntent){
        if(BuildConfig.STANDALONE_BUILD)return new org.json.JSONArray();
        org.json.JSONArray out=new org.json.JSONArray();
        try{
            String movieId=decodeCinemaIntentPart(rawIntent,1);
            if(movieId.isEmpty())return out;
            Context lazy=createPackageContext(
                "com.lazycatsoftware.lmd",
                Context.CONTEXT_INCLUDE_CODE|Context.CONTEXT_IGNORE_SECURITY
            );
            ClassLoader cl=lazy.getClassLoader();
                        ensureLazyMediaRuntime(lazy,cl);
            Class<?> qi=Class.forName("obf.qi",true,cl);
            java.lang.reflect.Method target=null;
            for(java.lang.reflect.Method m:qi.getDeclaredMethods()){
                if(!"OooOOO".equals(m.getName()))continue;
                Class<?>[] pt=m.getParameterTypes();
                if(pt.length==1&&pt[0]==String.class){target=m;break;}
            }
            if(target==null)return out;
            target.setAccessible(true);
            Object tree=target.invoke(null,movieId);
            if(tree==null)return out;
            collectLazyMediaUrls(tree,"",0,new java.util.HashSet<Integer>(),out);

            java.util.HashSet<String> seenUrls=new java.util.HashSet<>();
            org.json.JSONArray dedup=new org.json.JSONArray();
            for(int i=0;i<out.length();i++){
                org.json.JSONObject row=out.optJSONObject(i);
                if(row==null)continue;
                String u=row.optString("url","");
                if(u.isEmpty()||seenUrls.contains(u))continue;
                seenUrls.add(u);
                dedup.put(row);
            }
            Log.i("AbajCinema","FILMIX reflected streams="+dedup.length()+" id="+movieId);
            return dedup;
        }catch(Throwable e){
            Log.w("AbajCinema","FILMIX reflection failed: "+e.getClass().getSimpleName()+" "+String.valueOf(e.getMessage()));
            return out;
        }
    }

    public final class AbajNativeBridge {
        @JavascriptInterface public void checkStandaloneUpdate(){
            if(!BuildConfig.STANDALONE_BUILD)return;
            runOnUiThread(()->MainActivity.this.checkStandaloneUpdate(true));
        }
        @JavascriptInterface public void reconnectTelegram(){
            runOnUiThread(()->{
                if(isTv){Toast.makeText(MainActivity.this,"Для Android TV используйте привязку по QR-коду",Toast.LENGTH_LONG).show();return;}
                String nonce=java.util.UUID.randomUUID().toString().replace("-","");
                prefs.edit().putString("app_auth_nonce",nonce).apply();
                openExternal(Uri.parse(baseUrl()+"/api/app-auth/telegram-start?nonce="+Uri.encode(nonce)));
            });
        }
        @JavascriptInterface public int adjustVolume(int delta){
            AudioManager am=(AudioManager)getSystemService(Context.AUDIO_SERVICE);
            if(am==null)return -1;
            int max=Math.max(1,am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            int cur=am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int target=Math.max(0,Math.min(max,cur+delta));
            am.setStreamVolume(AudioManager.STREAM_MUSIC,target,0);
            return Math.round(target*100f/max);
        }
        @JavascriptInterface public int getVolumePercent(){
            AudioManager am=(AudioManager)getSystemService(Context.AUDIO_SERVICE);
            if(am==null)return -1;
            int max=Math.max(1,am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            return Math.round(am.getStreamVolume(AudioManager.STREAM_MUSIC)*100f/max);
        }
        @JavascriptInterface public void enterPlayerFullscreen(){
            if(isTv)return;
            runOnUiThread(()->{
                MainActivity.this.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
                enterMobilePlayerImmersive();
            });
        }
        @JavascriptInterface public void exitPlayerFullscreen(){
            if(isTv)return;
            runOnUiThread(()->{
                MainActivity.this.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
                exitMobilePlayerImmersive();
            });
        }
        @JavascriptInterface public void setRequestedOrientation(String orientation){
            if(isTv)return;
            runOnUiThread(()->{
                if("landscape".equalsIgnoreCase(orientation)){
                    MainActivity.this.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
                }else if("portrait".equalsIgnoreCase(orientation)){
                    MainActivity.this.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
                }else if("unspecified".equalsIgnoreCase(orientation)||"unlock".equalsIgnoreCase(orientation)){
                    MainActivity.this.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
                }
            });
        }
        @JavascriptInterface public void showKeyboard(){
            runOnUiThread(()->{
                try{
                    webView.requestFocus();
                    InputMethodManager imm=(InputMethodManager)getSystemService(Context.INPUT_METHOD_SERVICE);
                    if(imm!=null)imm.showSoftInput(webView,InputMethodManager.SHOW_IMPLICIT);
                }catch(Exception ignored){}
            });
        }
        @JavascriptInterface public void hideKeyboard(){
            runOnUiThread(()->{
                try{
                    InputMethodManager imm=(InputMethodManager)getSystemService(Context.INPUT_METHOD_SERVICE);
                    if(imm!=null)imm.hideSoftInputFromWindow(webView.getWindowToken(),0);
                }catch(Exception ignored){}
            });
        }
        @JavascriptInterface public void heartbeat(){
            lastWebHeartbeatAt=System.currentTimeMillis();
            tvRecoveryQueued=false;
            tvRecoveryStartedAt=0L;
        }
        @JavascriptInterface public void setPipPlaybackActive(boolean active){
            pipPlaybackActive=active&&!isTv;
            runOnUiThread(()->updatePictureInPictureParams());
        }
        @JavascriptInterface public void enterPictureInPicture(){
            if(isTv||!pipPlaybackActive)return;
            runOnUiThread(()->enterAbajPictureInPicture());
        }
        @JavascriptInterface public void nativeProbeStart(String rawUrl){
            if(!isTv||rawUrl==null)return;
            String url=rawUrl.trim();
            if(!(url.startsWith("http://")||url.startsWith("https://")))return;
            runOnUiThread(()->startNativeProbe(url));
        }
        @JavascriptInterface public void mobileCinemaStart(String rawUrl){
            if(isTv||rawUrl==null)return;
            String url=rawUrl.trim();
            if(!(url.startsWith("https://")||url.startsWith("http://")))return;
            runOnUiThread(()->startMobileCinema(url));
        }
        @JavascriptInterface public void mobileCinemaStop(){
            if(isTv)return;
            runOnUiThread(()->stopMobileCinema());
        }
        @JavascriptInterface public void cinemaNativeStart(String rawUrl,String rawProvider){
            if(!isTv||rawUrl==null)return;
            String url=rawUrl.trim();
            String provider=rawProvider==null?"":rawProvider.trim().toUpperCase(java.util.Locale.US);
            if(!(url.startsWith("http://")||url.startsWith("https://")))return;
            runOnUiThread(()->startNativeCinema(url,provider,null));
        }
        @JavascriptInterface public void cinemaNativeStartWithHeaders(String rawUrl,String rawProvider,String rawHeaders){
            if(!isTv||rawUrl==null)return;
            String url=rawUrl.trim();
            String provider=rawProvider==null?"":rawProvider.trim().toUpperCase(java.util.Locale.US);
            if(!(url.startsWith("http://")||url.startsWith("https://")))return;
            final java.util.HashMap<String,String> extra=new java.util.HashMap<>();
            try{
                org.json.JSONObject h=new org.json.JSONObject(rawHeaders==null?"{}":rawHeaders);
                java.util.Iterator<String> it=h.keys();
                while(it.hasNext()){
                    String k=it.next();
                    String v=h.optString(k,"");
                    if(k!=null&&!k.trim().isEmpty()&&!v.isEmpty())extra.put(k,v);
                }
            }catch(Exception ignored){}
            runOnUiThread(()->startNativeCinema(url,provider,extra));
        }
        @JavascriptInterface public void downloadMedia(String rawUrl,String rawName){
            if(rawUrl==null)return;
            final String url=rawUrl.trim();
            if(!(url.startsWith("http://")||url.startsWith("https://")))return;
            String name=rawName==null?"Abaj TV.mp4":rawName.trim();
            name=name.replaceAll("[\\\\/:*?\"<>|]+"," ").replaceAll("\\s+"," ").trim();
            if(name.isEmpty())name="Abaj TV.mp4";
            if(!name.toLowerCase(java.util.Locale.US).endsWith(".mp4"))name=name+".mp4";
            if(name.length()>150)name=name.substring(0,146)+".mp4";
            final String fileName=name;
            runOnUiThread(()->{
                try{
                    DownloadManager dm=(DownloadManager)getSystemService(DOWNLOAD_SERVICE);
                    if(dm==null)throw new IllegalStateException("DownloadManager unavailable");
                    DownloadManager.Request req=new DownloadManager.Request(Uri.parse(url));
                    req.setTitle(fileName);
                    req.setDescription("Abaj TV");
                    req.setMimeType("video/mp4");
                    req.setAllowedOverMetered(true);
                    req.setAllowedOverRoaming(true);
                    req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                    req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS,"Abaj TV/"+fileName);
                    dm.enqueue(req);
                    Toast.makeText(MainActivity.this,"Скачивание началось",Toast.LENGTH_SHORT).show();
                }catch(Exception e){
                    Log.w("AbajCinema","download failed",e);
                    Toast.makeText(MainActivity.this,"Не удалось начать скачивание",Toast.LENGTH_LONG).show();
                }
            });
        }

        @JavascriptInterface public void nativeProbeStop(){
            if(!isTv)return;
            runOnUiThread(()->stopNativeProbe(BuildConfig.STANDALONE_BUILD&&!nativeCinemaPlayback));
        }
        @JavascriptInterface public void watchIptvFrames(int token){
            if(!isTv||!BuildConfig.STANDALONE_BUILD)return;
            runOnUiThread(()->startStandaloneIptvFrameWatch(token));
        }
        @JavascriptInterface public void nativeProbePause(){
            if(!isTv)return;
            runOnUiThread(()->{if(nativeProbePlayer!=null)nativeProbePlayer.pause();});
        }
        @JavascriptInterface public void nativeProbeResume(){
            if(!isTv)return;
            runOnUiThread(()->{if(nativeProbePlayer!=null)nativeProbePlayer.play();});
        }
        @JavascriptInterface public void nativeProbeToggle(){
            if(!isTv)return;
            runOnUiThread(()->{
                if(nativeProbePlayer==null)return;
                if(nativeProbePlayer.isPlaying())nativeProbePlayer.pause();else nativeProbePlayer.play();
                boolean playing=nativeProbePlayer.isPlaying()||nativeProbePlayer.getPlayWhenReady();
                if(webView!=null){
                    try{webView.evaluateJavascript("window.__abajNativePlaybackState&&window.__abajNativePlaybackState("+(playing?"true":"false")+")",null);}catch(Exception ignored){}
                }
            });
        }
        @JavascriptInterface public void nativeSeekToMs(long positionMs){
            if(!isTv)return;
            runOnUiThread(()->{
                try{
                    if(nativeProbePlayer==null)return;
                    long duration=nativeProbePlayer.getDuration();
                    long target=Math.max(0L,positionMs);
                    if(duration>0L)target=Math.min(Math.max(0L,duration-250L),target);
                    final long seekToken=++nativeSeekGeneration;
                    final long seekTarget=target;
                    nativeProbePlayer.setPlayWhenReady(true);
                    nativeProbePlayer.seekTo(seekTarget);
                    nativeProbePlayer.play();
                    updateHandler.postDelayed(()->{
                        if(nativeProbePlayer==null||seekToken!=nativeSeekGeneration||!nativeCinemaPlayback)return;
                        int state=nativeProbePlayer.getPlaybackState();
                        if(state==Player.STATE_IDLE){
                            try{
                                nativeProbePlayer.prepare();
                                nativeProbePlayer.seekTo(seekTarget);
                                nativeProbePlayer.setPlayWhenReady(true);
                                nativeProbePlayer.play();
                            }catch(Exception ignored){}
                        }
                    },450);
                    updateHandler.postDelayed(()->{
                        if(nativeProbePlayer==null||seekToken!=nativeSeekGeneration||!nativeCinemaPlayback)return;
                        int state=nativeProbePlayer.getPlaybackState();
                        if(state!=Player.STATE_READY&&!nativeProbePlayer.isPlaying()){
                            try{
                                nativeProbePlayer.prepare();
                                nativeProbePlayer.seekTo(seekTarget);
                                nativeProbePlayer.setPlayWhenReady(true);
                                nativeProbePlayer.play();
                            }catch(Exception ignored){}
                        }
                    },2200);
                    Log.i("AbajCinema","seek absolute to="+seekTarget+" dur="+duration+" seekable="+nativeProbePlayer.isCurrentMediaItemSeekable());
                }catch(Exception e){
                    Log.w("AbajCinema","absolute seek failed "+e.getClass().getSimpleName());
                }
            });
        }
        @JavascriptInterface public void nativeSeekBy(int seconds){
            if(!isTv)return;
            runOnUiThread(()->{
                try{
                    if(nativeProbePlayer==null)return;
                    long duration=nativeProbePlayer.getDuration();
                    long target=Math.max(0L,nativeProbePlayer.getCurrentPosition()+(long)seconds*1000L);
                    if(duration>0L)target=Math.min(Math.max(0L,duration-250L),target);
                    final long seekToken=++nativeSeekGeneration;
                    final long seekTarget=target;
                    nativeProbePlayer.setPlayWhenReady(true);
                    nativeProbePlayer.seekTo(seekTarget);
                    nativeProbePlayer.play();
                    updateHandler.postDelayed(()->{
                        if(nativeProbePlayer==null||seekToken!=nativeSeekGeneration||!nativeCinemaPlayback)return;
                        int state=nativeProbePlayer.getPlaybackState();
                        if(state==Player.STATE_IDLE){
                            try{
                                nativeProbePlayer.prepare();
                                nativeProbePlayer.seekTo(seekTarget);
                                nativeProbePlayer.setPlayWhenReady(true);
                                nativeProbePlayer.play();
                            }catch(Exception ignored){}
                        }
                    },450);
                    updateHandler.postDelayed(()->{
                        if(nativeProbePlayer==null||seekToken!=nativeSeekGeneration||!nativeCinemaPlayback)return;
                        int state=nativeProbePlayer.getPlaybackState();
                        if(state!=Player.STATE_READY&&!nativeProbePlayer.isPlaying()){
                            try{
                                nativeProbePlayer.prepare();
                                nativeProbePlayer.seekTo(seekTarget);
                                nativeProbePlayer.setPlayWhenReady(true);
                                nativeProbePlayer.play();
                            }catch(Exception ignored){}
                        }
                    },2200);
                }catch(Exception e){
                    Log.w("AbajCinema","seek failed "+e.getClass().getSimpleName());
                }
            });
        }
        private long nativePlayerValue(boolean duration){
            if(nativeProbePlayer==null)return 0L;
            if(Looper.myLooper()==Looper.getMainLooper()){
                try{
                    long value=duration?nativeProbePlayer.getDuration():nativeProbePlayer.getCurrentPosition();
                    return value>0L?value:0L;
                }catch(Exception e){return 0L;}
            }
            final long[] value={0L};
            final java.util.concurrent.CountDownLatch latch=new java.util.concurrent.CountDownLatch(1);
            runOnUiThread(()->{
                try{
                    if(nativeProbePlayer!=null){
                        long v=duration?nativeProbePlayer.getDuration():nativeProbePlayer.getCurrentPosition();
                        value[0]=v>0L?v:0L;
                    }
                }catch(Exception ignored){}finally{latch.countDown();}
            });
            try{latch.await(120,java.util.concurrent.TimeUnit.MILLISECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}
            return value[0];
        }
        @JavascriptInterface public boolean nativeIsSeekable(){
            if(nativeProbePlayer==null)return false;
            if(Looper.myLooper()==Looper.getMainLooper()){
                try{return nativeProbePlayer.isCurrentMediaItemSeekable();}catch(Exception e){return false;}
            }
            final boolean[] value={false};
            final java.util.concurrent.CountDownLatch latch=new java.util.concurrent.CountDownLatch(1);
            runOnUiThread(()->{
                try{value[0]=nativeProbePlayer!=null&&nativeProbePlayer.isCurrentMediaItemSeekable();}
                catch(Exception ignored){}finally{latch.countDown();}
            });
            try{latch.await(120,java.util.concurrent.TimeUnit.MILLISECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}
            return value[0];
        }
        @JavascriptInterface public long nativePositionMs(){return nativePlayerValue(false);}
        @JavascriptInterface public long nativeDurationMs(){return nativePlayerValue(true);}
        @JavascriptInterface public boolean adFrameSupported(){
            return isTv&&Build.VERSION.SDK_INT>=Build.VERSION_CODES.N;
        }
        @JavascriptInterface public void captureTvAdFrame(String requestId){
            if(requestId==null||requestId.length()>80)return;
            runOnUiThread(()->captureNativeAdFrame(requestId));
        }
        @JavascriptInterface public void setNativeAdMuted(boolean muted){
            if(!isTv)return;
            runOnUiThread(()->{
                try{
                    nativeAdMuted=muted;
                    if(nativeProbePlayer!=null)nativeProbePlayer.setVolume(muted?0f:1f);
                    // Keep the SurfaceView alive so PixelCopy can observe the end
                    // of the promo. An opaque sibling covers its video instead.
                    if(nativeAdCover!=null){
                        nativeAdCover.setVisibility(muted?View.VISIBLE:View.GONE);
                        if(muted)nativeAdCover.bringToFront();
                    }
                    if(webView!=null&&muted)webView.bringToFront();
                }catch(Exception ignored){}
            });
        }
        @JavascriptInterface public String lazyMediaProviderMap(){
            if(BuildConfig.STANDALONE_BUILD)return "[]";
            org.json.JSONArray out=new org.json.JSONArray();
            try{
                Context lazy=createPackageContext(
                    "com.lazycatsoftware.lmd",
                    Context.CONTEXT_INCLUDE_CODE|Context.CONTEXT_IGNORE_SECURITY
                );
                ClassLoader cl=lazy.getClassLoader();
                            ensureLazyMediaRuntime(lazy,cl);
            Class<?> bv=Class.forName("obf.bv",true,cl);
                java.lang.reflect.Method values=bv.getMethod("values");
                Object[] all=(Object[])values.invoke(null);
                java.lang.reflect.Method mName=null,mAlt=null,mUrl=null,mCode=null;
                for(java.lang.reflect.Method m:bv.getDeclaredMethods()){
                    String n=m.getName();
                    if(m.getParameterTypes().length!=0)continue;
                    if("OooO0OO".equals(n))mName=m;
                    else if("OooO0Oo".equals(n))mAlt=m;
                    else if("OooO0oo".equals(n))mUrl=m;
                    else if("OooO0oO".equals(n))mCode=m;
                }
                if(mName!=null)mName.setAccessible(true);
                if(mAlt!=null)mAlt.setAccessible(true);
                if(mUrl!=null)mUrl.setAccessible(true);
                if(mCode!=null)mCode.setAccessible(true);
                for(int i=0;i<all.length;i++){
                    Object v=all[i];
                    org.json.JSONObject o=new org.json.JSONObject();
                    o.put("id",i);
                    try{
                        if(v instanceof java.lang.Enum)o.put("enum",((java.lang.Enum<?>)v).name());
                        else o.put("enum",String.valueOf(v));
                    }catch(Throwable ignored){o.put("enum",String.valueOf(v));}
                    try{o.put("string",String.valueOf(v));}catch(Throwable ignored){}
                    try{o.put("hash",String.valueOf(v.hashCode()));}catch(Throwable ignored){}
                    try{if(mName!=null)o.put("name",String.valueOf(mName.invoke(v)));}catch(Throwable ignored){}
                    try{if(mAlt!=null)o.put("alt",String.valueOf(mAlt.invoke(v)));}catch(Throwable ignored){}
                    try{if(mUrl!=null)o.put("url",String.valueOf(mUrl.invoke(v)));}catch(Throwable ignored){}
                    try{if(mCode!=null)o.put("code",String.valueOf(mCode.invoke(v)));}catch(Throwable ignored){}
                    out.put(o);
                }
            }catch(Throwable e){
                Log.w("AbajCinema","provider map failed: "+e.getClass().getSimpleName()+" "+String.valueOf(e.getMessage()));
            }
            return out.toString();
        }

        @JavascriptInterface public String lazyMediaInfo(){
            try{
                android.content.pm.PackageInfo pi=getPackageManager().getPackageInfo("com.lazycatsoftware.lmd",0);
                JSONObject o=new JSONObject();
                o.put("installed",true);
                o.put("version",pi.versionName==null?"":pi.versionName);
                if(BuildConfig.STANDALONE_BUILD){
                    o.put("embeddedPlayback",false);
                    o.put("playbackReason","search_only_interface");
                }
                return o.toString();
            }catch(Exception e){
                try{
                    JSONObject o=new JSONObject();
                    o.put("installed",false);
                    return o.toString();
                }catch(Exception ignored){return "{\"installed\":false}";}
            }
        }
        @JavascriptInterface public String getTvDeviceIdentity(){
            try{
                JSONObject o=new JSONObject();
                o.put("id",prefs.getString("abaj_persist_tv_device_id",""));
                o.put("secret",prefs.getString("abaj_persist_tv_device_secret",""));
                return o.toString();
            }catch(Exception e){return "{}";}
        }
        @JavascriptInterface public void saveTvDeviceIdentity(String id,String secret){
            if(id==null||secret==null||id.length()<8||secret.length()<8||id.length()>160||secret.length()>160)return;
            prefs.edit().putString("abaj_persist_tv_device_id",id).putString("abaj_persist_tv_device_secret",secret).apply();
        }
        // Public Android app capabilities only; playback authorization remains provider-controlled.
        @JavascriptInterface public String kinoPubInfo(){
            try{
                android.content.pm.PackageInfo pi=getPackageManager().getPackageInfo("com.kinopub",0);
                JSONObject o=new JSONObject();
                o.put("installed",true);
                o.put("version",pi.versionName==null?"":pi.versionName);
                return o.toString();
            }catch(Exception e){
                try{
                    JSONObject o=new JSONObject();
                    o.put("installed",false);
                    return o.toString();
                }catch(Exception ignored){return "{\"installed\":false}";}
            }
        }
        @JavascriptInterface public boolean openKinoPub(){
            try{
                Intent launch=getPackageManager().getLaunchIntentForPackage("com.kinopub");
                if(launch==null)return false;
                runOnUiThread(()->{
                    try{startActivity(launch);}catch(Exception ignored){}
                });
                return true;
            }catch(Exception e){return false;}
        }
        @JavascriptInterface public String kinoPubCatalog(String rawQuery){
            final String query=rawQuery==null?"":rawQuery.trim();
            org.json.JSONArray out=new org.json.JSONArray();
            java.util.LinkedHashSet<String> seen=new java.util.LinkedHashSet<>();
            try{
                android.content.pm.PackageInfo pi=getPackageManager().getPackageInfo(
                    "com.kinopub",android.content.pm.PackageManager.GET_PROVIDERS
                );
                android.content.pm.ProviderInfo[] providers=pi.providers;
                if(providers==null)return "[]";
                for(android.content.pm.ProviderInfo provider:providers){
                    if(provider==null||provider.authority==null||provider.authority.trim().isEmpty())continue;
                    if(!provider.exported)continue;
                    for(String authority0:provider.authority.split(";")){
                        String authority=authority0==null?"":authority0.trim();
                        if(authority.isEmpty())continue;
                        java.util.ArrayList<Uri> uris=new java.util.ArrayList<>();
                        Uri base=Uri.parse("content://"+authority);
                        uris.add(base);
                        uris.add(Uri.withAppendedPath(base,"videos"));
                        uris.add(Uri.withAppendedPath(base,"items"));
                        uris.add(Uri.withAppendedPath(base,"catalog"));
                        if(!query.isEmpty()){
                            uris.add(Uri.parse(base.toString()+"/search/"+Uri.encode(query)));
                            uris.add(Uri.parse(base.toString()+"/search_suggest_query/"+Uri.encode(query)));
                        }
                        for(Uri uri:uris){
                            if(out.length()>=180)break;
                            Cursor cur=null;
                            try{
                                cur=getContentResolver().query(uri,null,null,null,null);
                                if(cur==null)continue;
                                String[] cols=cur.getColumnNames();
                                int rows=0;
                                while(cur.moveToNext()&&out.length()<180&&rows<180){
                                    rows++;
                                    JSONObject o=new JSONObject();
                                    if(cols!=null){
                                        for(int ci=0;ci<cols.length;ci++){
                                            String cn=cols[ci];
                                            if(cn==null||cn.trim().isEmpty())continue;
                                            try{
                                                int type=cur.getType(ci);
                                                if(type==Cursor.FIELD_TYPE_NULL)continue;
                                                if(type==Cursor.FIELD_TYPE_INTEGER)o.put(cn,cur.getLong(ci));
                                                else if(type==Cursor.FIELD_TYPE_FLOAT)o.put(cn,cur.getDouble(ci));
                                                else if(type==Cursor.FIELD_TYPE_STRING)o.put(cn,cur.getString(ci));
                                            }catch(Throwable ignored){}
                                        }
                                    }
                                    String title=jsonText(o,"title","name","video_name","suggest_text_1","_display_name");
                                    if(title.isEmpty())continue;
                                    if(!query.isEmpty()){
                                        String low=(title+" "+jsonText(o,"subtitle","description","suggest_text_2")).toLowerCase(java.util.Locale.US);
                                        if(!low.contains(query.toLowerCase(java.util.Locale.US)))continue;
                                    }
                                    String poster=jsonText(o,"poster","poster_url","image","image_url","cover","thumb","thumbnail","suggest_result_card_image");
                                    String year=jsonText(o,"year","production_year","suggest_production_year");
                                    String intent=jsonText(o,"intent","url","link","uri","suggest_intent_data");
                                    String id=jsonText(o,"id","_id","video_id","item_id");
                                    String key=!intent.isEmpty()?intent:(title+"|"+year+"|"+poster);
                                    if(seen.contains(key))continue;
                                    seen.add(key);
                                    o.put("title",title);
                                    if(!poster.isEmpty())o.put("poster",poster);
                                    if(!year.isEmpty())o.put("year",year);
                                    if(!intent.isEmpty()){o.put("intent",intent);o.put("id",intent);}
                                    else if(!id.isEmpty())o.put("id",id);
                                    o.put("source","KINOPUB");
                                    out.put(o);
                                }
                            }catch(Throwable ignored){
                            }finally{
                                if(cur!=null)try{cur.close();}catch(Exception ignored){}
                            }
                        }
                    }
                }
            }catch(Throwable e){
                Log.w("AbajCinema","KinoPub catalog unavailable: "+e.getClass().getSimpleName()+" "+String.valueOf(e.getMessage()));
            }
            return out.toString();
        }
        @JavascriptInterface public boolean openKinoPubItem(String rawUri,String rawTitle){
            try{
                final String uriText=rawUri==null?"":rawUri.trim();
                final String title=rawTitle==null?"":rawTitle.trim();
                Intent i=null;
                if(!uriText.isEmpty()){
                    try{
                        i=new Intent(Intent.ACTION_VIEW,Uri.parse(uriText));
                        i.setPackage("com.kinopub");
                    }catch(Exception ignored){}
                }
                if(i==null&&!title.isEmpty()){
                    i=new Intent(Intent.ACTION_SEARCH);
                    i.setPackage("com.kinopub");
                    i.putExtra(SearchManager.QUERY,title);
                }
                if(i==null)return openKinoPub();
                final Intent target=i;
                runOnUiThread(()->{
                    try{startActivity(target);}catch(Exception e){
                        try{
                            Intent launch=getPackageManager().getLaunchIntentForPackage("com.kinopub");
                            if(launch!=null)startActivity(launch);
                        }catch(Exception ignored){}
                    }
                });
                return true;
            }catch(Exception e){return false;}
        }

        @JavascriptInterface public boolean openLazyMedia(){
            try{
                Intent launch=getPackageManager().getLaunchIntentForPackage("com.lazycatsoftware.lmd");
                if(launch==null)return false;
                runOnUiThread(()->{
                    try{startActivity(launch);}catch(Exception ignored){}
                });
                return true;
            }catch(Exception e){return false;}
        }
        @JavascriptInterface public boolean openLazyMediaSection(String section){
            try{
                String s=section==null?"":section.trim().toLowerCase();
                Uri uri;
                if("bookmarks".equals(s))uri=Uri.parse("tvhomechannels://com.lazycatsoftware.lmd/bookmarks");
                else if("history".equals(s))uri=Uri.parse("tvhomechannels://com.lazycatsoftware.lmd/history");
                else return openLazyMedia();
                Intent i=new Intent(Intent.ACTION_VIEW,uri);
                i.setPackage("com.lazycatsoftware.lmd");
                runOnUiThread(()->{
                    try{startActivity(i);}catch(Exception e){
                        try{
                            Intent launch=getPackageManager().getLaunchIntentForPackage("com.lazycatsoftware.lmd");
                            if(launch!=null)startActivity(launch);
                        }catch(Exception ignored){}
                    }
                });
                return true;
            }catch(Exception e){return false;}
        }
        @JavascriptInterface public String lazyMediaSearch(String rawQuery){
            String query=rawQuery==null?"":rawQuery.trim();
            org.json.JSONArray out=new org.json.JSONArray();
            Cursor cur=null;
            try{
                Uri base=Uri.parse("content://com.lazycatsoftware.lmd.tvsearch/search_suggest_query");
                try{
                    cur=getContentResolver().query(base,null,null,new String[]{query},null);
                }catch(Exception first){
                    try{
                        String[] projection=new String[]{
                            SearchManager.SUGGEST_COLUMN_TEXT_1,
                            "suggest_content_type",
                            "suggest_production_year",
                            "suggest_result_card_image",
                            SearchManager.SUGGEST_COLUMN_TEXT_2,
                            "suggest_duration",
                            SearchManager.SUGGEST_COLUMN_INTENT_DATA
                        };
                        cur=getContentResolver().query(base,projection,null,new String[]{query},null);
                    }catch(Exception ignored){}
                }
                if(cur==null)return "[]";
                int t1Col=cur.getColumnIndex(SearchManager.SUGGEST_COLUMN_TEXT_1);
                int typeCol=cur.getColumnIndex("suggest_content_type");
                int yearCol=cur.getColumnIndex("suggest_production_year");
                int posterCol=cur.getColumnIndex("suggest_result_card_image");
                int t2Col=cur.getColumnIndex(SearchManager.SUGGEST_COLUMN_TEXT_2);
                int durationCol=cur.getColumnIndex("suggest_duration");
                int dataCol=cur.getColumnIndex(SearchManager.SUGGEST_COLUMN_INTENT_DATA);
                int count=0;
                while(cur.moveToNext()&&count<180){
                    JSONObject o=new JSONObject();
                    if(t1Col>=0)o.put("title",cur.getString(t1Col));
                    if(typeCol>=0)o.put("content_type",cur.getString(typeCol));
                    if(yearCol>=0)o.put("year",cur.getString(yearCol));
                    if(posterCol>=0)o.put("poster",cur.getString(posterCol));
                    if(t2Col>=0)o.put("subtitle",cur.getString(t2Col));
                    if(durationCol>=0)o.put("duration",cur.getString(durationCol));
                    if(dataCol>=0){
                        String intent=cur.getString(dataCol);
                        o.put("intent",intent);
                        o.put("id",intent);
                        Log.i("AbajCinemaIntent","title="+(t1Col>=0?cur.getString(t1Col):"")+" intent="+intent);
                    }
                    try{
                        String[] cols=cur.getColumnNames();
                        if(cols!=null){
                            for(int ci=0;ci<cols.length;ci++){
                                String cn=cols[ci];
                                if(cn==null||cn.trim().isEmpty()||o.has(cn))continue;
                                try{
                                    int type=cur.getType(ci);
                                    if(type==Cursor.FIELD_TYPE_NULL)continue;
                                    if(type==Cursor.FIELD_TYPE_INTEGER)o.put(cn,cur.getLong(ci));
                                    else if(type==Cursor.FIELD_TYPE_FLOAT)o.put(cn,cur.getDouble(ci));
                                    else o.put(cn,cur.getString(ci));
                                }catch(Throwable ignored){}
                            }
                        }
                    }catch(Throwable ignored){}
                    out.put(o); count++;
                }
            }catch(Exception ignored){}finally{
                if(cur!=null)try{cur.close();}catch(Exception ignored){}
            }
            return out.toString();
        }
        @JavascriptInterface public void lazyMediaSearchAsync(String rawQuery,String rawRequestId){
            final String query=rawQuery==null?"":rawQuery;
            final String requestId=rawRequestId==null?"":rawRequestId.replaceAll("[^A-Za-z0-9_-]","");
            new Thread(()->{
                String result;
                try{result=lazyMediaSearch(query);}catch(Exception e){result="[]";}
                final String payload=result==null?"[]":result;
                runOnUiThread(()->{
                    if(webView==null)return;
                    String js="window.__abajLazyMediaResult&&window.__abajLazyMediaResult("+
                        JSONObject.quote(requestId)+","+payload+");";
                    try{webView.evaluateJavascript(js,null);}catch(Exception ignored){}
                });
            },"abaj-lazy-search").start();
        }
        @JavascriptInterface public void cinemaArticleDetailsAsync(String rawIntent,String provider,String rawRequestId){
            final String requestId=rawRequestId==null?"":rawRequestId.replaceAll("[^A-Za-z0-9_-]","");
            final String intent=rawIntent==null?"":rawIntent;
            final String p=provider==null?"":provider.trim().toUpperCase(java.util.Locale.US);
            if(requestId.isEmpty()||intent.isEmpty())return;
            new Thread(()->{
                org.json.JSONObject details=lazyArticleReflectDetails(intent,p);
                final String payload=details==null?"{}":details.toString();
                runOnUiThread(()->{
                    if(webView==null)return;
                    String js="window.__abajCinemaArticleDetails&&window.__abajCinemaArticleDetails("+
                        JSONObject.quote(requestId)+","+JSONObject.quote(p)+","+payload+");";
                    try{webView.evaluateJavascript(js,null);}catch(Exception ignored){}
                });
            },"abaj-cinema-details").start();
        }

        @JavascriptInterface public void cinemaLazyFolderAsync(String rawToken,String rawRequestId){
            final String token=rawToken==null?"":rawToken.replaceAll("[^A-Za-z0-9_-]","");
            final String requestId=rawRequestId==null?"":rawRequestId.replaceAll("[^A-Za-z0-9_-]","");
            if(token.isEmpty()||requestId.isEmpty())return;
            new Thread(()->{
                org.json.JSONArray rows=expandLazyCinemaFolder(token);
                final String payload=rows==null?"[]":rows.toString();
                runOnUiThread(()->{
                    if(webView==null)return;
                    String js="window.__abajCinemaLazyFolder&&window.__abajCinemaLazyFolder("+
                        JSONObject.quote(requestId)+","+payload+");";
                    try{webView.evaluateJavascript(js,null);}catch(Exception ignored){}
                });
            },"abaj-cinema-folder").start();
        }

        @JavascriptInterface public void cinemaProviderOptionsAsync(String rawIntent,String provider,String rawRequestId){
            final String requestId=rawRequestId==null?"":rawRequestId.replaceAll("[^A-Za-z0-9_-]","");
            final String intent=rawIntent==null?"":rawIntent;
            final String p=provider==null?"":provider.trim().toUpperCase(java.util.Locale.US);
            if(requestId.isEmpty()||intent.isEmpty())return;
            new Thread(()->{
                org.json.JSONArray rows="FILMIX".equals(p)?lazyFilmixReflectOptions(intent):lazyProviderReflectOptions(intent,p);
                final String payload=rows==null?"[]":rows.toString();
                runOnUiThread(()->{
                    if(webView==null)return;
                    String js="window.__abajCinemaProviderOptions&&window.__abajCinemaProviderOptions("+
                        JSONObject.quote(requestId)+","+JSONObject.quote(p)+","+payload+");";
                    try{webView.evaluateJavascript(js,null);}catch(Exception ignored){}
                });
            },"abaj-cinema-provider").start();
        }

        @JavascriptInterface public void filmixVideoOptionsAsync(String rawIntent,String rawRequestId){
            final String requestId=rawRequestId==null?"":rawRequestId.replaceAll("[^A-Za-z0-9_-]","");
            final String filmixId=decodeCinemaIntentPart(rawIntent,1);
            if(requestId.isEmpty()||filmixId.isEmpty())return;
            new Thread(()->{
                String payload="[]";
                try{
                    org.json.JSONArray reflected=lazyFilmixReflectOptions(rawIntent);
                    if(reflected!=null&&reflected.length()>0){
                        payload=reflected.toString();
                    }
                }catch(Throwable ignored){}
                if("[]".equals(payload)){
                    HttpURLConnection c=null;
                    BufferedReader br=null;
                    try{
                        URL u=new URL("https://filmix.moe/api/v2/movie/p-links/"+Uri.encode(filmixId));
                        c=(HttpURLConnection)u.openConnection();
                        c.setConnectTimeout(7000);
                        c.setReadTimeout(9000);
                        c.setRequestMethod("GET");
                        c.setRequestProperty("Accept","application/json");
                        c.setRequestProperty("X-Requested-With","XMLHttpRequest");
                        c.setRequestProperty("Referer","https://filmix.moe/");
                        c.setRequestProperty("User-Agent","Mozilla/5.0 (Android) AbajTV/"+BuildConfig.VERSION_NAME);
                        int code=c.getResponseCode();
                        InputStream in=code>=200&&code<400?c.getInputStream():c.getErrorStream();
                        if(in!=null){
                            br=new BufferedReader(new InputStreamReader(in,java.nio.charset.StandardCharsets.UTF_8));
                            StringBuilder sb=new StringBuilder();
                            String line;
                            while((line=br.readLine())!=null)sb.append(line);
                            String body=sb.toString().trim();
                            if(body.startsWith("[")&&body.endsWith("]"))payload=body;
                        }
                    }catch(Exception ignored){}finally{
                        if(br!=null)try{br.close();}catch(Exception ignored){}
                        if(c!=null)try{c.disconnect();}catch(Exception ignored){}
                    }
                }
                final String out=payload;
                runOnUiThread(()->{
                    if(webView==null)return;
                    String js="window.__abajFilmixVideoOptions&&window.__abajFilmixVideoOptions("+
                        JSONObject.quote(requestId)+","+out+");";
                    try{webView.evaluateJavascript(js,null);}catch(Exception ignored){}
                });
            },"abaj-filmix-options").start();
        }

        @JavascriptInterface public void resolveCinemaStream(String rawIntent,String rawTransport,String rawRequestId){
            final String requestId=(rawRequestId==null?"":rawRequestId).replaceAll("[^A-Za-z0-9_-]","");
            String raw=(rawTransport==null?"":rawTransport).trim().toUpperCase();
            String[] parts=raw.split("\\|",-1);
            final String provider=parts.length>=3?parts[0]:"";
            final String transport=parts.length>=3?parts[1]:(parts.length>0?parts[0]:"");
            final String quality=parts.length>=3?parts[2]:(parts.length>1?parts[1]:"");
            if(requestId.isEmpty())return;
            resolveCinemaStreamInternal(rawIntent,provider,transport,quality,requestId);
        }
        @JavascriptInterface public boolean openLazyMediaIntent(String raw){
            try{
                String value=raw==null?"":raw.trim();
                if(value.isEmpty())return false;
                Uri uri=Uri.parse(value);
                String scheme=uri.getScheme()==null?"":uri.getScheme().toLowerCase();
                if(scheme.isEmpty()){
                    String article=value.startsWith("/")?value.substring(1):value;
                    if(article.startsWith("article/"))article=article.substring("article/".length());
                    uri=Uri.parse("tvhomechannels://com.lazycatsoftware.lmd/article/"+Uri.encode(article));
                    scheme="tvhomechannels";
                }
                if(!("tvhomechannels".equals(scheme)||"http".equals(scheme)||"https".equals(scheme)))return false;
                Intent i=new Intent(Intent.ACTION_VIEW,uri);
                i.setPackage("com.lazycatsoftware.lmd");
                if(i.resolveActivity(getPackageManager())==null)return false;
                final Intent target=i;
                runOnUiThread(()->{
                    try{
                        startActivity(target);
                    }catch(Exception ignored){
                        try{
                            Intent launch=getPackageManager().getLaunchIntentForPackage("com.lazycatsoftware.lmd");
                            if(launch!=null)startActivity(launch);
                        }catch(Exception ignored2){}
                    }
                });
                return true;
            }catch(Exception e){return false;}
        }
    }
    private final Runnable periodicUpdateCheck=new Runnable(){
        @Override public void run(){
            checkForAppUpdate(true,false);
            updateHandler.postDelayed(this,30L*60L*1000L);
        }
    };

    private long storageSize(File file){
        if(file==null||!file.exists())return 0L;
        if(file.isFile())return Math.max(0L,file.length());
        long total=0L;
        File[] children=file.listFiles();
        if(children!=null)for(File child:children)total+=storageSize(child);
        return total;
    }

    private void collectCacheFiles(File file,java.util.ArrayList<File> out){
        if(file==null||!file.exists())return;
        if(file.isFile()){out.add(file);return;}
        File[] children=file.listFiles();
        if(children!=null)for(File child:children)collectCacheFiles(child,out);
    }

    private void deleteEmptyDirs(File dir){
        if(dir==null||!dir.isDirectory())return;
        File[] children=dir.listFiles();
        if(children!=null)for(File child:children)if(child.isDirectory())deleteEmptyDirs(child);
        children=dir.listFiles();
        if(children!=null&&children.length==0)try{dir.delete();}catch(Exception ignored){}
    }

    private void trimAppCache(long targetBytes){
        try{
            File cache=getCacheDir();
            long size=storageSize(cache);
            if(size<=targetBytes)return;
            java.util.ArrayList<File> files=new java.util.ArrayList<>();
            collectCacheFiles(cache,files);
            java.util.Collections.sort(files,(a,b)->Long.compare(a.lastModified(),b.lastModified()));
            for(File file:files){
                if(size<=targetBytes)break;
                long len=Math.max(0L,file.length());
                try{if(file.delete())size=Math.max(0L,size-len);}catch(Exception ignored){}
            }
            deleteEmptyDirs(cache);
        }catch(Exception e){Log.w("AbajStorage","cache trim failed",e);}
    }

    private void deleteOldUpdateApks(){
        try{
            File dir=getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            if(dir==null||!dir.exists())return;
            File[] files=dir.listFiles();
            if(files==null)return;
            for(File file:files){
                String name=file.getName();
                if(file.isFile()&&name.startsWith("AbajTV-update-")&&name.endsWith(".apk")){
                    try{file.delete();}catch(Exception ignored){}
                }
            }
        }catch(Exception e){Log.w("AbajStorage","old update cleanup failed",e);}
    }

    private void maintainStorage(){
        // Keep the persistent WebView HTTP image cache between launches.
        // Clearing it makes large IPTV playlists (e.g. Edo) download logos again.
        deleteOldUpdateApks();
        try{
            File webViewDir=new File(getApplicationInfo().dataDir,"app_webview");
            long webViewBytes=storageSize(webViewDir);
            Log.i("AbajStorage","Preserving WebView image cache; bytes="+webViewBytes);
        }catch(Exception e){Log.w("AbajStorage","WebView cache inspection failed",e);}
    }

    @Override protected void onCreate(Bundle savedInstanceState){
        super.onCreate(savedInstanceState); setTheme(R.style.AppTheme);
        UiModeManager uiModeManager=(UiModeManager)getSystemService(Context.UI_MODE_SERVICE);
        PackageManager pm=getPackageManager();
        boolean tvUi=uiModeManager!=null&&uiModeManager.getCurrentModeType()==Configuration.UI_MODE_TYPE_TELEVISION;
        boolean leanback=pm.hasSystemFeature("android.software.leanback");
        boolean television=pm.hasSystemFeature("android.hardware.type.television");
        isTv=tvUi||leanback||television;
        if(isTv){
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            setVolumeControlStream(AudioManager.STREAM_MUSIC);
            enterTvImmersive();
        }
        prefs=getSharedPreferences("facetalk_auth",MODE_PRIVATE); consumeAuthIntent(getIntent());
        deleteOldUpdateApks();
        // Preserve cached IPTV logo images across app restarts.
        fullscreenContainer=new FrameLayout(this);
        fullscreenContainer.setBackgroundColor(Color.BLACK);
        if(isTv){
            nativeProbeView=new PlayerView(this);
            nativeProbeView.setUseController(false);
            nativeProbeView.setBackgroundColor(Color.BLACK);
            fullscreenContainer.addView(nativeProbeView,new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT));
            nativeAdCover=new FrameLayout(this);
            nativeAdCover.setBackgroundColor(Color.rgb(2,8,23));
            nativeAdCover.setVisibility(View.GONE);
            ImageView logo=new ImageView(this);
            logo.setImageResource(R.drawable.abaj_tv_logo);
            logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
            int logoWidth=(int)(getResources().getDisplayMetrics().widthPixels*0.42f);
            nativeAdCover.addView(logo,new FrameLayout.LayoutParams(logoWidth,logoWidth/2,Gravity.CENTER));
            TextView contact=new TextView(this);
            contact.setText("@FaceTalkID_bot");
            contact.setTextColor(Color.WHITE);
            contact.setTextSize(20);
            contact.setGravity(Gravity.CENTER);
            FrameLayout.LayoutParams contactParams=new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT,Gravity.BOTTOM);
            contactParams.bottomMargin=(int)(48*getResources().getDisplayMetrics().density);
            nativeAdCover.addView(contact,contactParams);
            fullscreenContainer.addView(nativeAdCover,new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT));
        }
        webView=new WebView(this);
        // Keep the WebView transparent at the Android layer so the native
        // Media3 surface underneath can be revealed without recreating views.
        // Normal pages remain opaque because their HTML/CSS paints the blue UI.
        webView.setBackgroundColor(Color.TRANSPARENT);
        webView.setFocusable(true);
        webView.setFocusableInTouchMode(true);
        fullscreenContainer.addView(webView,new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(fullscreenContainer);
        webView.addJavascriptInterface(new AbajNativeBridge(),"AbajNative");
        if(BuildConfig.STANDALONE_BUILD)webView.addJavascriptInterface(new StandaloneNetworkBridge(this,webView,isTv),"StandaloneNetwork");
        if(BuildConfig.STANDALONE_BUILD)webView.addJavascriptInterface(new StandaloneEpgBridge(this,webView),"StandaloneEpg");
        maintainStorage();
        WebSettings s=webView.getSettings(); s.setJavaScriptEnabled(true); s.setDomStorageEnabled(true); s.setDatabaseEnabled(true); s.setMediaPlaybackRequiresUserGesture(false); s.setCacheMode(WebSettings.LOAD_DEFAULT); s.setAllowFileAccess(true); s.setAllowContentAccess(true); if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.LOLLIPOP)s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW); s.setUserAgentString(s.getUserAgentString()+" AbajTV-Android/"+BuildConfig.VERSION_NAME);
        if(BuildConfig.STANDALONE_BUILD){
            s.setUseWideViewPort(true);
            s.setLoadWithOverviewMode(false);
            s.setSupportZoom(false);
            s.setBuiltInZoomControls(false);
            s.setDisplayZoomControls(false);
            s.setTextZoom(100);
            webView.setInitialScale(0);
            webView.setVerticalScrollBarEnabled(false);
            webView.setHorizontalScrollBarEnabled(false);
        }
        if(isTv){
            s.setTextZoom(115);
            s.setBuiltInZoomControls(false);
            s.setDisplayZoomControls(false);
        }
        CookieManager.getInstance().setAcceptCookie(true); CookieManager.getInstance().setAcceptThirdPartyCookies(webView,true);
        webView.setWebChromeClient(new WebChromeClient(){
            @Override public boolean onConsoleMessage(android.webkit.ConsoleMessage message){
                if(BuildConfig.STANDALONE_BUILD && message!=null){
                    String detail=message.message()+" ("+message.sourceId()+":"+message.lineNumber()+")";
                    if(message.messageLevel()==android.webkit.ConsoleMessage.MessageLevel.ERROR){
                        Log.e("AbajStandaloneJS",detail);
                    }else{
                        Log.d("AbajStandaloneJS",detail);
                    }
                }
                return super.onConsoleMessage(message);
            }
            @Override public void onPermissionRequest(PermissionRequest request){runOnUiThread(()->handleWebPermission(request));}
            @Override public boolean onShowFileChooser(WebView view,ValueCallback<Uri[]> callback,FileChooserParams params){ if(fileCallback!=null)fileCallback.onReceiveValue(null); fileCallback=callback; try{Intent i=params!=null?params.createIntent():new Intent(Intent.ACTION_GET_CONTENT); if(params==null){i.addCategory(Intent.CATEGORY_OPENABLE);i.setType("*/*");} startActivityForResult(i,FILE_CHOOSER_REQUEST);return true;}catch(Exception e){fileCallback=null;return false;}}
            @Override public void onShowCustomView(View view, CustomViewCallback callback){
                if(customView!=null){callback.onCustomViewHidden();return;}
                customView=view;
                customViewCallback=callback;
                fullscreenContainer.addView(view,new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT));
                webView.setVisibility(View.GONE);
                getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN|
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION|
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                );
            }
            @Override public void onHideCustomView(){hideCustomView();}
        });
        webView.setWebViewClient(new WebViewClient(){
            @Override public boolean shouldOverrideUrlLoading(WebView view,WebResourceRequest request){ Uri uri=request.getUrl(); String url=uri.toString(), scheme=uri.getScheme()==null?"":uri.getScheme().toLowerCase(), host=uri.getHost()==null?"":uri.getHost().toLowerCase();
                if("facetalk".equals(scheme)&&"check-update".equalsIgnoreCase(uri.getHost())){if(!BuildConfig.PLAY_STORE_BUILD)checkForAppUpdate(true,true);return true;}
                if(BuildConfig.STANDALONE_BUILD&&!url.startsWith("file:///android_asset/standalone/")){openExternal(uri);return true;}
                if("facetalk".equals(scheme)&&"auth".equalsIgnoreCase(uri.getHost())){consumeAuthUri(uri);loadOrAuthorize();return true;}
                if(url.endsWith(".apk")||url.contains("/api/app-download")){if(!BuildConfig.PLAY_STORE_BUILD)downloadAndInstallApk(url);return true;}
                if(("http".equals(scheme)||"https".equals(scheme))&&"/api/app-auth/telegram-start".equals(uri.getPath())){openExternal(uri);return true;}
                if("tg".equals(scheme)||"t.me".equals(host)||"telegram.me".equals(host)){openExternal(uri);return true;}
                if(!"http".equals(scheme)&&!"https".equals(scheme)){openExternal(uri);return true;} return false; }
            @Override public void onPageFinished(WebView view,String url){
                super.onPageFinished(view,url);
                deliverPendingExternalMedia();
            }
        });
        if(!BuildConfig.PLAY_STORE_BUILD)registerApkDownloadReceiver();
        startTvHangWatchdog();
        loadOrAuthorize();
        if(!BuildConfig.PLAY_STORE_BUILD){
            updateHandler.postDelayed(()->checkForAppUpdate(true,false),2500L);
            if(isTv){
                updateHandler.postDelayed(new Runnable(){
                    @Override public void run(){
                        if(!isFinishing()&&!BuildConfig.PLAY_STORE_BUILD)checkForAppUpdate(false,false);
                        updateHandler.postDelayed(this,15L*60L*1000L);
                    }
                },15L*60L*1000L);
            }
            updateHandler.postDelayed(periodicUpdateCheck,30L*60L*1000L);
        }
    }

    private boolean nativeProbeHasUsableAudio(){
        try{
            if(nativeProbePlayer==null)return false;
            Tracks tracks=nativeProbePlayer.getCurrentTracks();
            if(tracks==null)return false;
            for(Tracks.Group group:tracks.getGroups()){
                if(group.getType()!=C.TRACK_TYPE_AUDIO)continue;
                for(int i=0;i<group.length;i++){
                    if(group.isTrackSupported(i))return true;
                }
            }
        }catch(Exception ignored){}
        return false;
    }

    private void deliverNativeAdFrame(String requestId,String frame,String status){
        if(webView==null||isFinishing()||!activityResumed)return;
        webView.evaluateJavascript("if(typeof nativeAdFrame==='function')nativeAdFrame("
            +JSONObject.quote(requestId)+","+JSONObject.quote(frame)+","+JSONObject.quote(status)+")",null);
    }
    private void captureNativeAdFrame(String requestId){
        if(Build.VERSION.SDK_INT<Build.VERSION_CODES.N||!isTv||!activityResumed
            ||nativeProbePlayer==null||!nativeProbePlayer.isPlaying()||nativeProbeView==null||nativeAdFrameBusy){
            deliverNativeAdFrame(requestId,"","not_ready");
            return;
        }
        final long epoch=nativeAdFrameEpoch;
        final Bitmap bitmap=Bitmap.createBitmap(640,360,Bitmap.Config.ARGB_8888);
        nativeAdFrameBusy=true;
        View surface=nativeProbeView.getVideoSurfaceView();
        if(surface instanceof SurfaceView){
            try{
                PixelCopy.request((SurfaceView)surface,bitmap,result->{
                    if(result==PixelCopy.SUCCESS)encodeNativeAdFrame(requestId,bitmap,epoch);
                    else{
                        bitmap.recycle();nativeAdFrameBusy=false;
                        deliverNativeAdFrame(requestId,"","copy_failed");
                    }
                },updateHandler);
            }catch(Exception e){
                bitmap.recycle();nativeAdFrameBusy=false;
                deliverNativeAdFrame(requestId,"","copy_failed");
            }
        }else if(surface instanceof TextureView){
            try{
                if(((TextureView)surface).getBitmap(bitmap)==null)throw new IllegalStateException();
                encodeNativeAdFrame(requestId,bitmap,epoch);
            }catch(Exception e){
                bitmap.recycle();nativeAdFrameBusy=false;
                deliverNativeAdFrame(requestId,"","copy_failed");
            }
        }else{
            bitmap.recycle();nativeAdFrameBusy=false;
            deliverNativeAdFrame(requestId,"","unsupported");
        }
    }
    private void encodeNativeAdFrame(String requestId,Bitmap bitmap,long epoch){
        try{
            adFrameExecutor.execute(()->{
                String encoded="";
                try{
                    ByteArrayOutputStream out=new ByteArrayOutputStream();
                    if(bitmap.compress(Bitmap.CompressFormat.JPEG,70,out)&&out.size()<=250000)
                        encoded=android.util.Base64.encodeToString(out.toByteArray(),android.util.Base64.NO_WRAP);
                }catch(Exception ignored){}
                finally{bitmap.recycle();}
                final String frame=encoded;
                runOnUiThread(()->{
                    nativeAdFrameBusy=false;
                    if(epoch!=nativeAdFrameEpoch){deliverNativeAdFrame(requestId,"","stale");return;}
                    deliverNativeAdFrame(requestId,frame,frame.isEmpty()?"encode_failed":"ok");
                });
            });
        }catch(Exception e){
            bitmap.recycle();nativeAdFrameBusy=false;
            deliverNativeAdFrame(requestId,"","encode_failed");
        }
    }

    private void configureNativeProbeSurface(String url){
        if(!isTv||nativeProbeView==null||fullscreenContainer==null)return;
        String host=Uri.parse(url==null?"":url).getHost();
        host=host==null?"":host.toLowerCase(java.util.Locale.ROOT);
        // B866 shows incorrect/cyan colors for some cinema decoders when Media3 is forced
        // through TextureView. Keep cinema on the default SurfaceView path. TextureView is
        // only retained for the legacy IPTV hosts where frame capture needs it.
        boolean b866=String.valueOf(Build.MODEL).toUpperCase(java.util.Locale.ROOT).contains("B866");
        boolean texture=b866&&(host.equals("stream.mcquack.net")||host.contains("ottclub")||host.contains("ott-club"));
        if(texture==nativeProbeTextureSurface)return;
        PlayerView replacement=texture
            ?(PlayerView)getLayoutInflater().inflate(R.layout.ott_native_player,fullscreenContainer,false)
            :new PlayerView(this);
        replacement.setUseController(false);
        replacement.setBackgroundColor(Color.BLACK);
        int index=fullscreenContainer.indexOfChild(nativeProbeView);
        nativeProbeView.setPlayer(null);
        fullscreenContainer.removeView(nativeProbeView);
        fullscreenContainer.addView(replacement,Math.max(0,index),new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT));
        nativeProbeView=replacement;
        nativeProbeTextureSurface=texture;
        if(nativeProbePlayer!=null)nativeProbeView.setPlayer(nativeProbePlayer);
    }

    private void ensureNativeProbePlayer(){
        if(!isTv||nativeProbeView==null||nativeProbePlayer!=null)return;
        DefaultLoadControl loadControl=new DefaultLoadControl.Builder()
            .setBufferDurationsMs(1500,12000,250,750)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build();
        nativeProbePlayer=new ExoPlayer.Builder(this).setLoadControl(loadControl).build();
        if(BuildConfig.STANDALONE_BUILD){
            nativeProbePlayer.setVideoFrameMetadataListener((presentationTimeUs,releaseTimeNs,format,mediaFormat)->{
                nativeIptvLastFrameAt=android.os.SystemClock.elapsedRealtime();
            });
        }
        nativeProbePlayer.setAudioAttributes(
            new AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            true
        );
        nativeProbeView.setPlayer(nativeProbePlayer);
        nativeProbePlayer.setVolume(nativeAdMuted?0f:1f);
        nativeProbePlayer.addListener(new Player.Listener(){
            @Override public void onRenderedFirstFrame(){
                nativeCinemaEverReady=true;
                long started=nativeProbeStartedAt;
                if(started<=0L)return;
                long elapsed=Math.max(0L,System.currentTimeMillis()-started);
                Log.i("AbajTVNativeProbe","first_frame_ms="+elapsed+" url="+nativeProbeUrl);
                nativeProbeStartedAt=0L;
                if(webView!=null){
                    final boolean hasAudio=nativeProbeHasUsableAudio();
                    webView.evaluateJavascript(
                        "if(typeof nativeProbeFirstFrame==='function')nativeProbeFirstFrame("+elapsed+","+hasAudio+")",
                        null
                    );
                }
            }
            @Override public void onPlaybackStateChanged(int state){
                if(!nativeCinemaPlayback||nativeProbePlayer==null)return;
                if(state==Player.STATE_READY){
                    nativeCinemaEverReady=true;
                    nativeCinemaLastProgressMs=Math.max(nativeCinemaLastProgressMs,Math.max(0L,nativeProbePlayer.getCurrentPosition()));
                    return;
                }
                if(state==Player.STATE_BUFFERING){
                    final long generation=nativeSeekGeneration;
                    updateHandler.postDelayed(()->{
                        if(!nativeCinemaPlayback||nativeProbePlayer==null||generation!=nativeSeekGeneration)return;
                        if(nativeProbePlayer.getPlaybackState()!=Player.STATE_BUFFERING)return;
                        long pos=Math.max(0L,nativeProbePlayer.getCurrentPosition());
                        nativeCinemaLastProgressMs=Math.max(nativeCinemaLastProgressMs,pos);
                        // Do not treat startup buffering as a playback stall.
                        // Recovery is only allowed after the player has really reached READY/first frame.
                        if(!nativeCinemaEverReady || nativeCinemaLastProgressMs<1500L){
                            Log.i("AbajCinema","startup_buffering pos_ms="+pos+" url="+nativeProbeUrl);
                            return;
                        }
                        long now=System.currentTimeMillis();
                        if(now-nativeCinemaLastLocalRecoverAt<12000L)return;
                        nativeCinemaLastLocalRecoverAt=now;
                        Log.w("AbajCinema","buffering_stall pos_ms="+pos+" url="+nativeProbeUrl);
                        if(webView!=null){
                            try{webView.evaluateJavascript("window.nativeCinemaStalled&&window.nativeCinemaStalled('buffering_stall',"+pos+")",null);}catch(Exception ignored){}
                        }
                    },6500L);
                }
            }
            @Override public void onPlayerError(PlaybackException error){
                long started=nativeProbeStartedAt;
                long elapsed=started>0L?Math.max(0L,System.currentTimeMillis()-started):0L;
                String code=error==null?"unknown":error.getErrorCodeName();
                Log.w("AbajTVNativeProbe","error_ms="+elapsed+" code="+code+" url="+nativeProbeUrl);
                nativeProbeStartedAt=0L;
                if(webView!=null){
                    String safe=code.replace("\\","\\\\").replace("'","\\'");
                    webView.evaluateJavascript(
                        "if(typeof nativeProbeError==='function')nativeProbeError('"+safe+"')",
                        null
                    );
                }
                try{nativeProbePlayer.stop();nativeProbePlayer.clearMediaItems();}catch(Exception ignored){}
            }
        });
    }
    private void startNativeProbe(String url){
        if(!isTv||nativeProbeView==null)return;
        try{
            nativeSeekGeneration++;
            nativeCinemaPlayback=false;
            configureNativeProbeSurface(url);
            ensureNativeProbePlayer();
            if(nativeProbePlayer==null)return;
            nativeAdFrameEpoch++;
            nativeProbeUrl=url;
            nativeProbeStartedAt=System.currentTimeMillis();
            nativeProbePlayer.setMediaItem(MediaItem.fromUri(Uri.parse(url)),true);
            nativeProbePlayer.prepare();
            nativeProbePlayer.play();
        }catch(Exception e){
            Log.w("AbajTVNativeProbe","start_error "+e.getClass().getSimpleName());
            nativeProbeStartedAt=0L;
        }
    }
    private void startMobileCinema(String url){
        if(isTv||fullscreenContainer==null)return;
        try{
            stopMobileCinema();
            mobileCinemaView=new PlayerView(this);
            mobileCinemaView.setUseController(true);
            mobileCinemaView.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING);
            mobileCinemaView.setBackgroundColor(Color.BLACK);
            fullscreenContainer.addView(mobileCinemaView,new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT));
            // Prefer AVC/H.264 when KinoPub provides an alternative rendition.
            // The Honor mobile HEVC Main10 decoder reported DECODING_FAILED;
            // do not affect the independent Android TV player.
            androidx.media3.exoplayer.trackselection.DefaultTrackSelector mobileSelector=
                new androidx.media3.exoplayer.trackselection.DefaultTrackSelector(this);
            mobileSelector.setParameters(mobileSelector.buildUponParameters()
                .setPreferredVideoMimeType(MimeTypes.VIDEO_H264)
                .setExceedRendererCapabilitiesIfNecessary(false));
            // If the device's preferred HEVC decoder fails, let Media3 try an
            // alternative installed decoder (including software fallback).
            // Mobile-only; Android TV's renderer factory is untouched.
            androidx.media3.exoplayer.DefaultRenderersFactory mobileRenderers=
                new androidx.media3.exoplayer.DefaultRenderersFactory(this)
                    .setEnableDecoderFallback(true);
            mobileCinemaPlayer=new ExoPlayer.Builder(this,mobileRenderers)
                .setTrackSelector(mobileSelector).build();
            mobileCinemaView.setPlayer(mobileCinemaPlayer);
            // Report real Media3 decoder/network failures to the existing Railway
            // cinema diagnostics instead of leaving a silent black screen.
            mobileCinemaPlayer.addListener(new Player.Listener(){
                private boolean firstVideoFrameReported=false;
                @Override public void onRenderedFirstFrame(){
                    if(firstVideoFrameReported)return;
                    firstVideoFrameReported=true;
                    if(webView!=null)webView.evaluateJavascript(
                        "if(typeof cinemaDiag==='function')cinemaDiag('first_video_frame',"+
                        "{provider:'KINOPUB',player:'media3_mobile',playable:true})",null);
                }
                @Override public void onTracksChanged(Tracks tracks){
                    StringBuilder video=new StringBuilder();
                    StringBuilder audio=new StringBuilder();
                    for(Tracks.Group group:tracks.getGroups()){
                        for(int i=0;i<group.length;i++){
                            if(!group.isTrackSelected(i))continue;
                            androidx.media3.common.Format f=group.getTrackFormat(i);
                            String detail=String.valueOf(f.sampleMimeType)+"/"+
                                String.valueOf(f.codecs)+"/"+f.width+"x"+f.height;
                            if(group.getType()==C.TRACK_TYPE_VIDEO)video.append(detail);
                            if(group.getType()==C.TRACK_TYPE_AUDIO)audio.append(detail);
                        }
                    }
                    if(webView!=null){
                        String script="if(typeof cinemaDiag==='function')cinemaDiag('selected_tracks',"+
                            "{provider:'KINOPUB',player:'media3_mobile',video:"+
                            org.json.JSONObject.quote(video.toString())+",audio:"+
                            org.json.JSONObject.quote(audio.toString())+"})";
                        webView.evaluateJavascript(script,null);
                    }
                }
                @Override public void onPlayerError(androidx.media3.common.PlaybackException error){
                    String detail=error.getErrorCodeName()+": "+String.valueOf(error.getMessage());
                    Log.e("AbajMobileCinema","4K playback failed: "+detail,error);
                    if(webView!=null){
                        String script="if(typeof cinemaDiag==='function')cinemaDiag('playback_error',"+
                            "{provider:'KINOPUB',player:'media3_mobile',playable:false,code:"+
                            org.json.JSONObject.quote(error.getErrorCodeName())+",message:"+
                            org.json.JSONObject.quote(detail)+"})";
                        webView.evaluateJavascript(script,null);
                    }
                    Toast.makeText(MainActivity.this,"4K: "+error.getErrorCodeName(),Toast.LENGTH_LONG).show();
                }
            });
            Uri uri=Uri.parse(url);
            String path=uri.getPath()==null?"":uri.getPath().toLowerCase(java.util.Locale.ROOT);
            MediaItem.Builder item=new MediaItem.Builder().setUri(uri);
            if(path.endsWith(".m3u8"))item.setMimeType(MimeTypes.APPLICATION_M3U8);
            else if(path.endsWith(".mpd"))item.setMimeType(MimeTypes.APPLICATION_MPD);
            mobileCinemaPlayer.setMediaItem(item.build());
            mobileCinemaPlayer.prepare();
            mobileCinemaPlayer.play();
        }catch(Exception e){
            Log.e("AbajMobileCinema","Media3 startup failed",e);
            stopMobileCinema();
        }
    }
    private void stopMobileCinema(){
        if(mobileCinemaPlayer!=null){
            try{mobileCinemaPlayer.release();}catch(Exception ignored){}
            mobileCinemaPlayer=null;
        }
        if(mobileCinemaView!=null){
            mobileCinemaView.setPlayer(null);
            if(fullscreenContainer!=null)fullscreenContainer.removeView(mobileCinemaView);
            mobileCinemaView=null;
        }
    }
    private void startNativeCinema(String url,String provider,java.util.Map<String,String> extraHeaders){
        if(!isTv||nativeProbeView==null)return;
        try{
            nativeSeekGeneration++;
            nativeCinemaPlayback=true;
            nativeAdMuted=false;
            if(nativeAdCover!=null)nativeAdCover.setVisibility(View.GONE);
            configureNativeProbeSurface(url);
            ensureNativeProbePlayer();
            if(nativeProbePlayer==null)return;
            nativeProbePlayer.setVolume(1f);
            AudioManager audio=(AudioManager)getSystemService(Context.AUDIO_SERVICE);
            if(audio!=null){
                try{audio.requestAudioFocus(null,AudioManager.STREAM_MUSIC,AudioManager.AUDIOFOCUS_GAIN);}catch(Exception ignored){}
            }
            java.util.HashMap<String,String> headers=new java.util.HashMap<>();
            headers.put("User-Agent","Mozilla/5.0 (Android) AbajTV/"+BuildConfig.VERSION_NAME);
            if("FILMIX".equals(provider)){
                headers.put("Referer","https://filmix.moe/");
                String cookie=CookieManager.getInstance().getCookie("https://filmix.moe/");
                if(cookie!=null&&!cookie.trim().isEmpty())headers.put("Cookie",cookie);
            }else if("HDREZKA".equals(provider)){
                headers.put("Referer","https://hdrezka.ag/");
            }
            if(extraHeaders!=null){
                for(java.util.Map.Entry<String,String> e:extraHeaders.entrySet()){
                    if(e.getKey()!=null&&e.getValue()!=null&&!e.getKey().trim().isEmpty()){
                        headers.put(e.getKey(),e.getValue());
                    }
                }
            }
            DefaultHttpDataSource.Factory httpFactory=new DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setDefaultRequestProperties(headers);
            DefaultMediaSourceFactory mediaFactory=new DefaultMediaSourceFactory(httpFactory);
            nativeAdFrameEpoch++;
            nativeProbeUrl=url;
            nativeCinemaLastLocalRecoverAt=0L;
            nativeCinemaEverReady=false;
            nativeCinemaLastProgressMs=0L;
            nativeProbeStartedAt=System.currentTimeMillis();
            Uri mediaUri=Uri.parse(url);
            String mediaPath=mediaUri.getPath()==null?"":mediaUri.getPath().toLowerCase(java.util.Locale.ROOT);
            MediaItem.Builder mediaBuilder=new MediaItem.Builder().setUri(mediaUri);
            if(mediaPath.endsWith(".mpd"))mediaBuilder.setMimeType(MimeTypes.APPLICATION_MPD);
            else if(mediaPath.endsWith(".m3u8"))mediaBuilder.setMimeType(MimeTypes.APPLICATION_M3U8);
            else if(mediaPath.endsWith(".mp4")||mediaPath.endsWith(".m4v"))
                mediaBuilder.setMimeType(MimeTypes.VIDEO_MP4);
            MediaItem mediaItem=mediaBuilder.build();
            nativeProbePlayer.setMediaSource(
                mediaFactory.createMediaSource(mediaItem),true
            );
            nativeProbePlayer.prepare();
            nativeProbePlayer.play();
            Log.i("AbajCinema","native cinema start provider="+provider);
        }catch(Exception e){
            Log.w("AbajCinema","native cinema start failed "+e.getClass().getSimpleName()+" "+String.valueOf(e.getMessage()));
            nativeProbeStartedAt=0L;
        }
    }
    private void startStandaloneIptvFrameWatch(final int token){
        if(nativeProbePlayer==null||nativeCinemaPlayback)return;
        final ExoPlayer player=nativeProbePlayer;
        final long generation=++nativeIptvWatchGeneration;
        nativeIptvLastFrameAt=android.os.SystemClock.elapsedRealtime();
        updateHandler.postDelayed(new Runnable(){
            private long stableSince=0L;
            private boolean healthySent=false;
            @Override public void run(){
                if(generation!=nativeIptvWatchGeneration||player!=nativeProbePlayer||nativeCinemaPlayback||isFinishing())return;
                long now=android.os.SystemClock.elapsedRealtime();
                if(!activityResumed||!player.getPlayWhenReady()){
                    nativeIptvLastFrameAt=now;
                    stableSince=0L;
                }else if(now-nativeIptvLastFrameAt>=9000L){
                    Log.w("AbajTVNativeProbe","IPTV decoder frame timeout");
                    stopNativeProbe(true);
                    if(webView!=null)webView.evaluateJavascript("window.nativeIptvDecoderStalled&&window.nativeIptvDecoderStalled("+token+")",null);
                    return;
                }else if(now-nativeIptvLastFrameAt<2500L){
                    if(stableSince==0L)stableSince=now;
                    if(!healthySent&&now-stableSince>=6000L){
                        healthySent=true;
                        if(webView!=null)webView.evaluateJavascript("window.nativeIptvDecoderHealthy&&window.nativeIptvDecoderHealthy("+token+")",null);
                    }
                }else stableSince=0L;
                updateHandler.postDelayed(this,2000L);
            }
        },2000L);
    }
    private void stopNativeProbe(boolean release){
        nativeIptvWatchGeneration++;
        nativeSeekGeneration++;
        nativeCinemaPlayback=false;
        nativeAdFrameEpoch++;
        nativeProbeStartedAt=0L;
        nativeProbeUrl="";
        nativeCinemaEverReady=false;
        nativeCinemaLastProgressMs=0L;
        if(nativeProbePlayer!=null){
            try{nativeProbePlayer.stop();nativeProbePlayer.clearMediaItems();}catch(Exception ignored){}
            if(release){
                try{nativeProbePlayer.release();}catch(Exception ignored){}
                nativeProbePlayer=null;
                if(nativeProbeView!=null)nativeProbeView.setPlayer(null);
            }
        }
    }

    private void startTvHangWatchdog(){
        if(!isTv)return;
        lastWebHeartbeatAt=System.currentTimeMillis();
        tvWatchdogExecutor.scheduleAtFixedRate(()->{
            if(!activityResumed||webView==null)return;
            long now=System.currentTimeMillis();
            long stale=now-lastWebHeartbeatAt;
            if(BuildConfig.STANDALONE_BUILD){
                if(stale>=30000L&&!tvRecoveryQueued&&now-lastStandaloneWebRecoveryAt>=90000L){
                    tvRecoveryQueued=true;
                    lastStandaloneWebRecoveryAt=now;
                    runOnUiThread(()->{
                        if(!activityResumed||isFinishing()||webView==null||System.currentTimeMillis()-lastWebHeartbeatAt<30000L){tvRecoveryQueued=false;return;}
                        try{stopNativeProbe(true);webView.stopLoading();loadOrAuthorize();}catch(Exception ignored){}
                        finally{tvRecoveryQueued=false;}
                    });
                }
                return;
            }
            if(stale>=12000L&&!tvRecoveryQueued){
                tvRecoveryQueued=true;
                tvRecoveryStartedAt=now;
                runOnUiThread(()->{
                    try{
                        if(webView!=null){
                            webView.stopLoading();
                            loadOrAuthorize();
                        }
                    }catch(Exception ignored){}
                });
                return;
            }
            if(tvRecoveryQueued&&tvRecoveryStartedAt>0L&&now-tvRecoveryStartedAt>=13000L&&stale>=25000L){
                restartTvProcess();
            }
        },5L,5L,TimeUnit.SECONDS);
    }
    private void restartTvProcess(){
        if(!isTv)return;
        try{
            Intent launch=getPackageManager().getLaunchIntentForPackage(getPackageName());
            if(launch==null)return;
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_CLEAR_TASK);
            int flags=PendingIntent.FLAG_UPDATE_CURRENT;
            if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.M)flags|=PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi=PendingIntent.getActivity(this,9917,launch,flags);
            AlarmManager am=(AlarmManager)getSystemService(Context.ALARM_SERVICE);
            if(am!=null)am.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP,android.os.SystemClock.elapsedRealtime()+1200L,pi);
            android.os.Process.killProcess(android.os.Process.myPid());
        }catch(Exception ignored){}
    }

    private void enterTvImmersive(){
        if(!isTv)return;
        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_FULLSCREEN|
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION|
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY|
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN|
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION|
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        );
    }

    private void enterMobilePlayerImmersive(){
        if(isTv)return;
        if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.R){
            try{
                getWindow().setDecorFitsSystemWindows(false);
                android.view.WindowInsetsController c=getWindow().getInsetsController();
                if(c!=null){
                    c.hide(android.view.WindowInsets.Type.statusBars()|android.view.WindowInsets.Type.navigationBars());
                    c.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            }catch(Exception ignored){}
        }else{
            getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN|
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION|
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY|
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN|
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION|
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            );
        }
    }

    private void exitMobilePlayerImmersive(){
        if(isTv)return;
        if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.R){
            try{
                getWindow().setDecorFitsSystemWindows(true);
                android.view.WindowInsetsController c=getWindow().getInsetsController();
                if(c!=null)c.show(android.view.WindowInsets.Type.statusBars()|android.view.WindowInsets.Type.navigationBars());
            }catch(Exception ignored){}
        }else{
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        }
    }

    private String baseUrl(){String b=BuildConfig.WEB_APP_URL==null?"":BuildConfig.WEB_APP_URL.trim(); if(!b.startsWith("http://")&&!b.startsWith("https://")&&!b.isEmpty())b="https://"+b; while(b.endsWith("/"))b=b.substring(0,b.length()-1); return b;}
    private String ensureAuthNonce(){String n=prefs.getString("app_auth_nonce","");if(n==null||n.trim().isEmpty()){n=UUID.randomUUID().toString().replace("-","");prefs.edit().putString("app_auth_nonce",n).apply();}return n;}
    private boolean hasSignedAuth(){return !prefs.getString("ft_uid","").isEmpty()&&!prefs.getString("ft_ts","").isEmpty()&&!prefs.getString("ft_sig","").isEmpty();}
    private void loadOrAuthorize(){
        if(BuildConfig.STANDALONE_BUILD){webView.loadUrl("file:///android_asset/standalone/index.html?source="+(isTv?"android_tv":"android")+(isTv?"&tv=1":""));return;}
        String init=prefs.getString("telegram_init_data","");
        if(!isTv&&!hasSignedAuth()){
            String nonce=ensureAuthNonce();
            showTelegramLinkScreen();
            if(!telegramLaunchAttempted){telegramLaunchAttempted=true;openExternal(Uri.parse(baseUrl()+"/api/app-auth/telegram-start?nonce="+Uri.encode(nonce)));}
            return;
        }
        if(isTv&&(init==null||init.trim().isEmpty())&&!hasSignedAuth()){loadAbajTv("");return;}
        loadAbajTv(init==null?"":init);
    }
    private void showTelegramLinkScreen(){String nonce=ensureAuthNonce();String updateButton=BuildConfig.PLAY_STORE_BUILD?"":"<button class='s' onclick=\"location.href='facetalk://check-update'\">Проверить обновление</button>";String h="<!doctype html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'><style>body{margin:0;background:linear-gradient(180deg,#061f59,#009cff);color:#fff;font-family:sans-serif;display:flex;align-items:center;justify-content:center;min-height:100vh;text-align:center;padding:24px;box-sizing:border-box}.b{max-width:380px;background:rgba(3,20,64,.78);border:1px solid rgba(255,255,255,.18);border-radius:24px;padding:28px;box-shadow:0 15px 45px rgba(0,0,0,.35)}p{color:#d6edff;line-height:1.5}button{width:100%;margin-top:14px;border:0;border-radius:15px;padding:15px;background:#00a6ff;color:white;font-weight:800;font-size:16px}.s{background:#123b78}</style></head><body><div class='b'><h2>Abaj TV</h2><p>Привяжите приложение к Telegram. После подтверждения просто вернитесь сюда.</p><button onclick=\"location.href='"+baseUrl()+"/api/app-auth/telegram-start?nonce="+Uri.encode(nonce)+"'\">Привязать через Telegram</button>"+updateButton+"</div></body></html>"; webView.loadDataWithBaseURL("https://abajtv.local/",h,"text/html","UTF-8",null);}
    private void loadAbajTv(String init){
        String b=baseUrl();
        if(b.isEmpty()){showTelegramLinkScreen();return;}
        int p=b.indexOf('#'); if(p>=0)b=b.substring(0,p);
        String sep=b.contains("?")?"&":"?";
        String source=isTv?"android_tv":"android";
        String tv=isTv?"&tv=1":"";
        String fragment=(init!=null&&!init.trim().isEmpty())
            ?"#tgWebAppData="+Uri.encode(init)+"&tgWebAppVersion=8.0&tgWebAppPlatform="+(isTv?"android_tv":"android")
            :"";
        String deviceName=isTv?(android.os.Build.MANUFACTURER+" "+android.os.Build.MODEL).trim():"Android";
        String uid=prefs.getString("ft_uid",""); String ts=prefs.getString("ft_ts",""); String sig=prefs.getString("ft_sig","");
        String signedAuth=(!uid.isEmpty()&&!ts.isEmpty()&&!sig.isEmpty())?("&ft_uid="+Uri.encode(uid)+"&ft_ts="+Uri.encode(ts)+"&ft_sig="+Uri.encode(sig)):"";
        webView.loadUrl(b+sep+"app=1&source="+source+tv+"&device_name="+Uri.encode(deviceName)+"&app_version="+Uri.encode(BuildConfig.VERSION_NAME)+"&app_version_code="+BuildConfig.VERSION_CODE+signedAuth+"&ota="+System.currentTimeMillis()+fragment);
        webView.requestFocus();
    }
    private boolean consumeExternalMediaIntent(Intent i){
        if(i==null)return false;
        final String action=i.getAction()==null?"":i.getAction();
        if(!Intent.ACTION_VIEW.equals(action)&&!Intent.ACTION_SEND.equals(action))return false;
        Uri data=i.getData();
        if(data==null&&Intent.ACTION_SEND.equals(action)){
            try{data=i.getParcelableExtra(Intent.EXTRA_STREAM);}catch(Exception ignored){}
            if(data==null){
                try{
                    String text=i.getStringExtra(Intent.EXTRA_TEXT);
                    if(text!=null)data=Uri.parse(text.trim());
                }catch(Exception ignored){}
            }
        }
        if(data==null)return false;
        final String scheme=data.getScheme()==null?"":data.getScheme().toLowerCase(java.util.Locale.US);
        if(!("http".equals(scheme)||"https".equals(scheme)||"content".equals(scheme)||"file".equals(scheme)))return false;
        final String type=i.getType()==null?"":i.getType().toLowerCase(java.util.Locale.US);
        final String raw=data.toString();
        final String low=raw.toLowerCase(java.util.Locale.US);
        final boolean mediaMime=type.startsWith("video/")||type.contains("mpegurl")||type.contains("dash+xml")||type.contains("octet-stream");
        final boolean mediaPath=low.contains(".m3u8")||low.contains(".mp4")||low.contains(".mkv")||
            low.contains(".webm")||low.contains(".mpd")||low.contains(".ts?");
        if(!mediaMime&&!mediaPath)return false;
        if(raw.length()>8192)return false;
        JSONObject headers=new JSONObject();
        try{
            Bundle extras=i.getExtras();
            if(extras!=null){
                for(String name:new String[]{"headers","http_headers","httpHeaders"}){
                    Object value=extras.get(name);
                    if(value instanceof Bundle){
                        Bundle provided=(Bundle)value;
                        for(String key:provided.keySet()){
                            Object v=provided.get(key);
                            if(key!=null&&v instanceof String)appendExternalMediaHeader(headers,key,(String)v);
                        }
                    }else if(value instanceof String){
                        try{
                            JSONObject provided=new JSONObject((String)value);
                            java.util.Iterator<String> keys=provided.keys();
                            while(keys.hasNext()){
                                String key=keys.next();
                                appendExternalMediaHeader(headers,key,provided.optString(key,""));
                            }
                        }catch(Exception ignored){}
                    }
                }
                for(String key:new String[]{"User-Agent","Referer","Origin"}){
                    String value=i.getStringExtra(key);
                    if(value!=null)appendExternalMediaHeader(headers,key,value);
                }
            }
        }catch(Exception ignored){}
        try{
            if(Intent.ACTION_VIEW.equals(action)&&("content".equals(scheme)||"file".equals(scheme)))
                getContentResolver().takePersistableUriPermission(data,Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }catch(Exception ignored){}
        pendingExternalMediaUrl=raw;
        String title=i.getStringExtra(Intent.EXTRA_TITLE);
        if(title==null||title.trim().isEmpty())title=i.getStringExtra("title");
        pendingExternalMediaTitle=title==null?"":title;
        pendingExternalMediaHeaders=headers.toString();
        externalMediaDeliveryAttempts=0;
        if(webView!=null)runOnUiThread(this::deliverPendingExternalMedia);
        return true;
    }
    private void appendExternalMediaHeader(JSONObject target,String key,String value){
        if(key==null||value==null||value.length()>4096)return;
        String normalized=key.trim().toLowerCase(java.util.Locale.US);
        final String safe;
        switch(normalized){
            case "user-agent":safe="User-Agent";break;
            case "referer":safe="Referer";break;
            case "origin":safe="Origin";break;
            case "cookie":safe="Cookie";break;
            case "authorization":safe="Authorization";break;
            default:return;
        }
        try{target.put(safe,value);}catch(Exception ignored){}
    }
    private void deliverPendingExternalMedia(){
        if(webView==null)return;
        final String url=pendingExternalMediaUrl;
        if(url==null||url.isEmpty())return;
        if(externalMediaDeliveryAttempts++>36)return;
        final String title=pendingExternalMediaTitle==null?"":pendingExternalMediaTitle;
        final String headers=pendingExternalMediaHeaders==null?"{}":pendingExternalMediaHeaders;
        final String script="(function(){"+
            "if(typeof window.__abajOpenExternalMedia!=='function')return false;"+
            "window.__abajOpenExternalMedia("+JSONObject.quote(url)+","+
                JSONObject.quote(title)+",'LAZYMEDIA',"+headers+");"+
            "return true;})()";
        try{
            webView.evaluateJavascript(script,value->{
                if(!url.equals(pendingExternalMediaUrl))return;
                if("true".equals(String.valueOf(value))){
                    pendingExternalMediaUrl="";
                    pendingExternalMediaTitle="";
                    pendingExternalMediaHeaders="{}";
                    externalMediaDeliveryAttempts=0;
                }else{
                    externalMediaDeliveryHandler.postDelayed(this::deliverPendingExternalMedia,350);
                }
            });
        }catch(Exception e){
            externalMediaDeliveryHandler.postDelayed(this::deliverPendingExternalMedia,350);
        }
    }
    private void consumeAuthIntent(Intent i){if(i!=null){consumeAuthUri(i.getData());consumeExternalMediaIntent(i);}}
    private void saveSignedAuth(String uid,String ts,String sig){if(uid==null||ts==null||sig==null||uid.isEmpty()||ts.isEmpty()||sig.isEmpty())return;prefs.edit().putString("ft_uid",uid).putString("ft_ts",ts).putString("ft_sig",sig).remove("app_auth_nonce").apply();}
    private void checkPendingAppAuth(){
        if(isTv)return;
        String nonce=prefs.getString("app_auth_nonce","");
        if(nonce==null||nonce.isEmpty())return;
        new Thread(()->{
            HttpURLConnection c=null;
            try{
                c=(HttpURLConnection)new URL(baseUrl()+"/api/app-auth/status?nonce="+Uri.encode(nonce)).openConnection();
                c.setConnectTimeout(8000);c.setReadTimeout(8000);c.setUseCaches(false);
                if(c.getResponseCode()!=200)return;
                BufferedReader br=new BufferedReader(new InputStreamReader(c.getInputStream()));StringBuilder sb=new StringBuilder();String line;while((line=br.readLine())!=null)sb.append(line);br.close();
                JSONObject j=new JSONObject(sb.toString());
                if(!j.optBoolean("paired",false))return;
                String uid=j.optString("ft_uid","");String ts=j.optString("ft_ts","");String sig=j.optString("ft_sig","");
                if(uid.isEmpty()||ts.isEmpty()||sig.isEmpty())return;
                saveSignedAuth(uid,ts,sig);
                runOnUiThread(()->{Toast.makeText(this,"Telegram подключён",Toast.LENGTH_SHORT).show();loadAbajTv("");});
            }catch(Exception ignored){}finally{if(c!=null)c.disconnect();}
        },"abajtv-auth-check").start();
    }
    private void consumeAuthUri(Uri u){if(u==null||!"facetalk".equalsIgnoreCase(u.getScheme())||!"auth".equalsIgnoreCase(u.getHost()))return; String init=u.getQueryParameter("init_data"); String uid=u.getQueryParameter("ft_uid"); String ts=u.getQueryParameter("ft_ts"); String sig=u.getQueryParameter("ft_sig"); if((init==null||init.trim().isEmpty())&&(uid==null||uid.trim().isEmpty()))return; android.content.SharedPreferences.Editor ed=prefs.edit(); if(init!=null&&!init.trim().isEmpty())ed.putString("telegram_init_data",init); ed.apply(); saveSignedAuth(uid,ts,sig); telegramLaunchAttempted=true;Toast.makeText(this,"Telegram подключён",Toast.LENGTH_SHORT).show();}
    @Override protected void onNewIntent(Intent intent){
        super.onNewIntent(intent);
        setIntent(intent);
        boolean media=consumeExternalMediaIntent(intent);
        if(!media){
            consumeAuthUri(intent==null?null:intent.getData());
            loadOrAuthorize();
        }
    }

    
    private String sha256File(File file) throws Exception {
        java.security.MessageDigest digest=java.security.MessageDigest.getInstance("SHA-256");
        try(InputStream in=new java.io.FileInputStream(file)){
            byte[] buf=new byte[65536];
            int n;
            while((n=in.read(buf))>=0)if(n>0)digest.update(buf,0,n);
        }
        StringBuilder hex=new StringBuilder(64);
        for(byte b:digest.digest())hex.append(String.format(java.util.Locale.US,"%02x",b&0xff));
        return hex.toString();
    }
    private void announceStandaloneUpdateStatus(String state,String message){
        if(!BuildConfig.STANDALONE_BUILD)return;
        final String code="window.__abajStandaloneUpdateStatus&&window.__abajStandaloneUpdateStatus("+
            JSONObject.quote(state)+","+JSONObject.quote(message)+")";
        runOnUiThread(()->{
            try{if(webView!=null)webView.evaluateJavascript(code,null);}catch(Exception ignored){}
        });
    }
    private String fetchStandaloneReleaseChecksum(String checksumUrl) throws Exception {
        HttpURLConnection connection=null;
        try{
            connection=(HttpURLConnection)new URL(checksumUrl).openConnection();
            connection.setConnectTimeout(12000);
            connection.setReadTimeout(15000);
            connection.setInstanceFollowRedirects(true);
            connection.setRequestProperty("User-Agent","ABAJ-TV-Standalone/"+BuildConfig.VERSION_NAME);
            connection.setRequestProperty("Cache-Control","no-cache");
            int status=connection.getResponseCode();
            if(status!=200)throw new IOException("GitHub checksum HTTP "+status);
            StringBuilder body=new StringBuilder();
            try(BufferedReader reader=new BufferedReader(new InputStreamReader(connection.getInputStream(),"UTF-8"))){
                String line;
                while((line=reader.readLine())!=null&&body.length()<10000){
                    String trimmed=line.trim();
                    if(trimmed.matches("(?i)[0-9a-f]{64}\\s+\\*?(?:.*/)?AbajTV-Standalone\\.apk")){
                        return trimmed.split("\\s+")[0].toLowerCase(java.util.Locale.US);
                    }
                    body.append(line).append('\n');
                }
            }
            throw new IOException("SHA256SUMS.txt не содержит контрольную сумму APK");
        }finally{
            if(connection!=null)connection.disconnect();
        }
    }

    private void checkStandaloneUpdate(boolean showResult){
        if(updateCheckRunning||updateDownloadRunning){
            if(showResult)announceStandaloneUpdateStatus("busy","Проверка или загрузка уже выполняется");
            return;
        }
        final long now=System.currentTimeMillis();
        if(!showResult&&now-lastUpdateCheckAt<30L*60L*1000L)return;
        lastUpdateCheckAt=now;
        updateCheckRunning=true;
        if(showResult)announceStandaloneUpdateStatus("checking","Проверяю обновление GitHub…");
        new Thread(()->{
            final String latestUrl="https://github.com/edgar198282-ux/FaceTalkAi/releases/download/abajtv-standalone-latest/AbajTV-Standalone.apk";
            final String checksumUrl="https://github.com/edgar198282-ux/FaceTalkAi/releases/download/abajtv-standalone-latest/SHA256SUMS.txt";
            String digest="";
            String target=latestUrl;
            long assetSize=0L;
            try{
                HttpURLConnection api=null;
                try{
                    URL url=new URL("https://api.github.com/repos/edgar198282-ux/FaceTalkAi/releases/tags/abajtv-standalone-latest");
                    api=(HttpURLConnection)url.openConnection();
                    api.setConnectTimeout(10000);
                    api.setReadTimeout(12000);
                    api.setRequestProperty("Accept","application/vnd.github+json");
                    api.setRequestProperty("User-Agent","ABAJ-TV-Standalone/"+BuildConfig.VERSION_NAME);
                    api.setRequestProperty("Cache-Control","no-cache");
                    int status=api.getResponseCode();
                    if(status!=200)throw new IOException("GitHub API HTTP "+status);
                    StringBuilder body=new StringBuilder();
                    try(BufferedReader reader=new BufferedReader(new InputStreamReader(api.getInputStream(),"UTF-8"))){
                        String line;
                        while((line=reader.readLine())!=null&&body.length()<100000)body.append(line);
                    }
                    JSONObject release=new JSONObject(body.toString());
                    org.json.JSONArray assets=release.optJSONArray("assets");
                    JSONObject apkAsset=null;
                    if(assets!=null)for(int i=0;i<assets.length();i++){
                        JSONObject item=assets.optJSONObject(i);
                        if(item!=null&&"AbajTV-Standalone.apk".equals(item.optString("name",""))){
                            apkAsset=item;
                            break;
                        }
                    }
                    if(apkAsset==null)throw new IOException("APK отсутствует в релизе");
                    String apiDigest=apkAsset.optString("digest","").toLowerCase(java.util.Locale.US);
                    if(!apiDigest.matches("sha256:[0-9a-f]{64}"))throw new IOException("GitHub API не предоставил SHA256");
                    if(!latestUrl.equals(apkAsset.optString("browser_download_url","")))throw new IOException("Неверная ссылка APK");
                    digest=apiDigest.substring(7);
                    assetSize=apkAsset.optLong("size",0L);
                    String releaseSha=release.optString("target_commitish","");
                    if(releaseSha.matches("[a-fA-F0-9]{40}")){
                        target="https://github.com/edgar198282-ux/FaceTalkAi/releases/download/abajtv-standalone-"+releaseSha+"/AbajTV-Standalone.apk";
                    }
                }catch(Exception apiError){
                    Log.w("AbajStandaloneUpdate","GitHub API недоступен, использую SHA256SUMS.txt",apiError);
                    digest=fetchStandaloneReleaseChecksum(checksumUrl);
                    assetSize=0L;
                    target=latestUrl;
                }finally{
                    if(api!=null)api.disconnect();
                }
                String currentSha=prefs.getString("standalone_local_apk_sha_"+BuildConfig.VERSION_CODE,"");
                if(!currentSha.matches("[0-9a-f]{64}")){
                    currentSha=sha256File(new File(getApplicationInfo().sourceDir));
                    prefs.edit().putString("standalone_local_apk_sha_"+BuildConfig.VERSION_CODE,currentSha).apply();
                }
                if(digest.equalsIgnoreCase(currentSha)){
                    if(showResult){
                        announceStandaloneUpdateStatus("latest","Установлена последняя версия ABAJ TV");
                        runOnUiThread(()->Toast.makeText(this,"ABAJ TV уже обновлён",Toast.LENGTH_LONG).show());
                    }
                    return;
                }
                long lastPrompt=prefs.getLong("standalone_update_attempt_at",0L);
                String lastDigest=prefs.getString("standalone_update_attempt_digest","");
                if(!showResult&&digest.equals(lastDigest)&&now-lastPrompt<24L*60L*60L*1000L)return;
                expectedStandaloneApkSha256=digest;
                expectedStandaloneApkSize=assetSize;
                prefs.edit().putLong("standalone_update_attempt_at",now).putString("standalone_update_attempt_digest",digest).apply();
                if(showResult)announceStandaloneUpdateStatus("downloading","Найдена новая версия · загрузка APK…");
                final String downloadUrl=target;
                runOnUiThread(()->{
                    if(!isFinishing()&&!updateDownloadRunning){
                        if(activityResumed)Toast.makeText(this,"Найдена новая ABAJ TV. Загружаю APK…",Toast.LENGTH_LONG).show();
                        downloadAndInstallApk(downloadUrl);
                    }
                });
            }catch(Exception ex){
                Log.w("AbajStandaloneUpdate","Update check failed",ex);
                if(showResult){
                    announceStandaloneUpdateStatus("error","GitHub недоступен · повторить");
                    runOnUiThread(()->Toast.makeText(this,"Не удалось получить обновление GitHub",Toast.LENGTH_LONG).show());
                }
            }finally{
                updateCheckRunning=false;
            }
        },"abaj-standalone-update").start();
    }

    private void checkForAppUpdate(boolean force,boolean showResult){if(BuildConfig.STANDALONE_BUILD){checkStandaloneUpdate(showResult);return;} String b=baseUrl(); if(b.isEmpty()||updateCheckRunning||updateDownloadRunning)return; long n=System.currentTimeMillis(); if(!force&&n-lastUpdateCheckAt<60000L)return; lastUpdateCheckAt=n;updateCheckRunning=true; new Thread(()->{HttpURLConnection c=null;try{URL u=new URL(b+"/api/app-release?ts="+System.currentTimeMillis());c=(HttpURLConnection)u.openConnection();c.setConnectTimeout(10000);c.setReadTimeout(10000);c.setUseCaches(false);c.setRequestProperty("Cache-Control","no-cache");int http=c.getResponseCode();if(http!=200)throw new IllegalStateException("HTTP "+http);BufferedReader br=new BufferedReader(new InputStreamReader(c.getInputStream()));StringBuilder sb=new StringBuilder();String line;while((line=br.readLine())!=null)sb.append(line);br.close();JSONObject j=new JSONObject(sb.toString());boolean available=j.optBoolean("available",false);int latest=j.optInt("version_code",0);String download=j.optString("download_url",""); if(!available||latest<=0||download.isEmpty()){if(showResult)runOnUiThread(()->Toast.makeText(this,"Новая APK ещё не опубликована на сервер обновлений",Toast.LENGTH_LONG).show());return;} if(latest<=BuildConfig.VERSION_CODE){if(showResult)runOnUiThread(()->Toast.makeText(this,"Установлена последняя версия",Toast.LENGTH_LONG).show());return;} if(!showResult){
    long lastAt=prefs.getLong("last_auto_update_at",0L);
    long minInterval=isTv?15L*60L*1000L:24L*60L*60L*1000L;
    if(System.currentTimeMillis()-lastAt<minInterval)return;
} final String url=download.startsWith("http")?download:b+download; if(!showResult)prefs.edit().putInt("last_auto_update_code",latest).putLong("last_auto_update_at",System.currentTimeMillis()).apply();runOnUiThread(()->{if(!isFinishing()&&!updateDownloadRunning){if(activityResumed)Toast.makeText(this,"Найдено обновление Abaj TV. Загружаю…",Toast.LENGTH_LONG).show();downloadAndInstallApk(url);}});}catch(Exception e){if(showResult)runOnUiThread(()->Toast.makeText(this,"Сервер обновлений недоступен",Toast.LENGTH_LONG).show());}finally{updateCheckRunning=false;if(c!=null)c.disconnect();}},"abajtv-update-check").start();}

    private void finishApkDownload(long id){if(id<=0||id!=pendingApkDownloadId)return;DownloadManager dm=(DownloadManager)getSystemService(DOWNLOAD_SERVICE);if(dm==null)return;DownloadManager.Query q=new DownloadManager.Query().setFilterById(id);try(Cursor cur=dm.query(q)){if(cur==null||!cur.moveToFirst())return;int status=cur.getInt(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));if(status==DownloadManager.STATUS_SUCCESSFUL){pendingApkDownloadId=-1L;updateDownloadRunning=false;pendingApkUri=dm.getUriForDownloadedFile(id);runOnUiThread(this::requestInstallOrOpen);return;}if(status==DownloadManager.STATUS_FAILED){int reason=cur.getInt(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON));pendingApkDownloadId=-1L;updateDownloadRunning=false;runOnUiThread(()->Toast.makeText(MainActivity.this,"Ошибка загрузки обновления ("+reason+")",Toast.LENGTH_LONG).show());}}catch(Exception ignored){}}
    private void pollApkDownload(long id,int attempt){if(id<=0||id!=pendingApkDownloadId)return;finishApkDownload(id);if(id!=pendingApkDownloadId)return;if(attempt>=300){pendingApkDownloadId=-1L;updateDownloadRunning=false;runOnUiThread(()->Toast.makeText(MainActivity.this,"Загрузка обновления не завершилась",Toast.LENGTH_LONG).show());return;}updateHandler.postDelayed(()->pollApkDownload(id,attempt+1),1000L);}
    private void registerApkDownloadReceiver(){if(downloadReceiver!=null)return;downloadReceiver=new BroadcastReceiver(){@Override public void onReceive(Context context,Intent intent){if(!DownloadManager.ACTION_DOWNLOAD_COMPLETE.equals(intent.getAction()))return;long id=intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID,-1L);finishApkDownload(id);}};IntentFilter f=new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);if(Build.VERSION.SDK_INT>=33)registerReceiver(downloadReceiver,f,Context.RECEIVER_EXPORTED);else registerReceiver(downloadReceiver,f);}
    private void downloadAndInstallApk(String rawUrl){
        if(rawUrl==null||rawUrl.trim().isEmpty()||updateDownloadRunning)return;
        updateDownloadRunning=true;
        pendingApkDownloadId=-1L;
        pendingApkUri=null;
        new Thread(()->{
            HttpURLConnection c=null;
            try{
                URL u=new URL(rawUrl);
                c=(HttpURLConnection)u.openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(60000);
                c.setInstanceFollowRedirects(true);
                c.setUseCaches(false);
                c.setRequestProperty("Cache-Control","no-cache");
                c.setRequestProperty("User-Agent","AbajTV-Updater/"+BuildConfig.VERSION_NAME);
                int code=c.getResponseCode();
                if(code<200||code>=300)throw new IllegalStateException("HTTP "+code);
                File dir=getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                if(dir==null)throw new IllegalStateException("No downloads directory");
                if(!dir.exists()&&!dir.mkdirs())throw new IllegalStateException("Cannot create downloads directory");
                File apk=new File(dir,"AbajTV-update-"+System.currentTimeMillis()+".apk");
                long total=0;
                try(InputStream in=c.getInputStream();FileOutputStream out=new FileOutputStream(apk)){
                    byte[] buf=new byte[65536]; int n;
                    while((n=in.read(buf))!=-1){out.write(buf,0,n);total+=n;}
                    out.flush();
                }
                if(total<300000L)throw new IllegalStateException("APK too small: "+total);
                if(BuildConfig.STANDALONE_BUILD){
                    if(expectedStandaloneApkSize>0&&total!=expectedStandaloneApkSize)
                        throw new IllegalStateException("Размер APK не совпадает с GitHub");
                    try(java.util.zip.ZipFile zip=new java.util.zip.ZipFile(apk)){
                        if(zip.getEntry("AndroidManifest.xml")==null||zip.getEntry("classes.dex")==null)
                            throw new IllegalStateException("APK неполный или повреждён");
                    }
                    final String expected=expectedStandaloneApkSha256;
                    if(!expected.matches("[0-9a-f]{64}")||!expected.equalsIgnoreCase(sha256File(apk)))
                        throw new IllegalStateException("SHA256 обновления не совпадает с GitHub");
                    android.content.pm.PackageInfo candidate=getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(),0);
                    if(candidate==null||!getPackageName().equals(candidate.packageName))
                        throw new IllegalStateException("Несовпадение пакета обновления");
                    long nextCode=Build.VERSION.SDK_INT>=28?candidate.getLongVersionCode():candidate.versionCode;
                    if(nextCode<=BuildConfig.VERSION_CODE)
                        throw new IllegalStateException("Новая версия не выше установленной");
                }
                Uri uri=FileProvider.getUriForFile(this,getPackageName()+".fileprovider",apk);
                pendingApkUri=uri;
                updateDownloadRunning=false;
                runOnUiThread(this::requestInstallOrOpen);
            }catch(Exception ex){
                updateDownloadRunning=false;
                runOnUiThread(()->Toast.makeText(this,"Ошибка загрузки обновления: "+ex.getMessage(),Toast.LENGTH_LONG).show());
            }finally{if(c!=null)c.disconnect();}
        },"abajtv-apk-download").start();
    }
    private void requestInstallOrOpen(){
        if(pendingApkUri==null||!activityResumed||!hasWindowFocus()||isFinishing())return;
        if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.O&&!getPackageManager().canRequestPackageInstalls()){
            try{
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:"+getPackageName())));
                Toast.makeText(this,"Разрешите Abaj TV устанавливать обновления",Toast.LENGTH_LONG).show();
            }catch(Exception ignored){}
            return;
        }
        Uri u=pendingApkUri;
        pendingApkUri=null;
        openPackageInstaller(u);
    }
    private void openPackageInstaller(Uri apkUri){if(apkUri==null)return;try{
        Toast.makeText(this,"Обновление скачано. Подтвердите установку новой версии Abaj TV.",Toast.LENGTH_LONG).show();
        Intent install=new Intent(Intent.ACTION_INSTALL_PACKAGE);
        install.setDataAndType(apkUri,"application/vnd.android.package-archive");
        install.setClipData(ClipData.newRawUri("ABAJ TV update",apkUri));
        install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_ACTIVITY_NEW_TASK);
        if(install.resolveActivity(getPackageManager())==null){
            install.setAction(Intent.ACTION_VIEW);
        }
        startActivity(install);
    }catch(Exception e){
        Toast.makeText(this,"APK скачан, но установщик не открылся",Toast.LENGTH_LONG).show();
    }}
    private void handleWebPermission(PermissionRequest r){if(r==null)return;if(BuildConfig.PLAY_STORE_BUILD){r.deny();return;}boolean mic=false,cam=false;for(String x:r.getResources()){if(PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(x))mic=true;if(PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(x))cam=true;}boolean mg=!mic||Build.VERSION.SDK_INT<23||checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED;boolean cg=!cam||Build.VERSION.SDK_INT<23||checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED;if(mg&&cg){r.grant(r.getResources());return;}pendingWebPermission=r;if(Build.VERSION.SDK_INT>=23)requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO,Manifest.permission.CAMERA},MEDIA_PERMISSION_REQUEST);else r.grant(r.getResources());}
    @Override public void onRequestPermissionsResult(int requestCode,String[] permissions,int[] grantResults){super.onRequestPermissionsResult(requestCode,permissions,grantResults);if(requestCode!=MEDIA_PERMISSION_REQUEST||pendingWebPermission==null)return;PermissionRequest r=pendingWebPermission;pendingWebPermission=null;boolean ok=true;for(int x:grantResults)if(x!=PackageManager.PERMISSION_GRANTED)ok=false;if(ok)r.grant(r.getResources());else r.deny();}
    @Override protected void onActivityResult(int requestCode,int resultCode,Intent data){
        super.onActivityResult(requestCode,resultCode,data);
        if(requestCode!=FILE_CHOOSER_REQUEST||fileCallback==null)return;
        ValueCallback<Uri[]> callback=fileCallback;
        fileCallback=null;
        Uri[] result=null;
        if(resultCode==Activity.RESULT_OK&&data!=null){
            android.content.ClipData clips=data.getClipData();
            if(clips!=null&&clips.getItemCount()>0){
                java.util.ArrayList<Uri> selected=new java.util.ArrayList<>();
                for(int n=0;n<clips.getItemCount();n++){
                    Uri uri=clips.getItemAt(n).getUri();
                    if(uri!=null&&!selected.contains(uri))selected.add(uri);
                }
                if(!selected.isEmpty())result=selected.toArray(new Uri[0]);
            }
            if(result==null&&data.getData()!=null)result=new Uri[]{data.getData()};
            if(result==null)result=WebChromeClient.FileChooserParams.parseResult(resultCode,data);
        }
        callback.onReceiveValue(result);
    }
    private void updatePictureInPictureParams(){
        if(isTv||Build.VERSION.SDK_INT<Build.VERSION_CODES.O)return;
        try{
            PictureInPictureParams.Builder b=new PictureInPictureParams.Builder()
                .setAspectRatio(new Rational(16,9));
            if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.S){
                b.setAutoEnterEnabled(pipPlaybackActive);
                b.setSeamlessResizeEnabled(true);
            }
            setPictureInPictureParams(b.build());
        }catch(Exception ignored){}
    }

    private void enterAbajPictureInPicture(){
        if(isTv||!pipPlaybackActive||Build.VERSION.SDK_INT<Build.VERSION_CODES.O||isInPictureInPictureMode())return;
        try{
            PictureInPictureParams.Builder b=new PictureInPictureParams.Builder()
                .setAspectRatio(new Rational(16,9));
            if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.S){
                b.setAutoEnterEnabled(true);
                b.setSeamlessResizeEnabled(true);
            }
            enterPictureInPictureMode(b.build());
        }catch(Exception ignored){}
    }

    @Override protected void onUserLeaveHint(){
        super.onUserLeaveHint();
        if(!isTv&&pipPlaybackActive&&Build.VERSION.SDK_INT>=Build.VERSION_CODES.O&&Build.VERSION.SDK_INT<Build.VERSION_CODES.S){
            enterAbajPictureInPicture();
        }
    }

    @Override public void onPictureInPictureModeChanged(boolean isInPictureInPictureMode, Configuration newConfig){
        super.onPictureInPictureModeChanged(isInPictureInPictureMode,newConfig);
        if(webView!=null){
            webView.evaluateJavascript(
                "if(typeof setNativePipMode==='function')setNativePipMode("+(isInPictureInPictureMode?"true":"false")+")",
                null
            );
        }
    }

    @Override protected void onPause(){
        activityResumed=false;
        if(isTv&&webView!=null){
            webView.evaluateJavascript("if(typeof suspendTvPlayback==='function')suspendTvPlayback()",null);
        }
        super.onPause();
    }

    @Override protected void onResume(){
        super.onResume();
        activityResumed=true;
        lastWebHeartbeatAt=System.currentTimeMillis();
        tvRecoveryQueued=false;
        tvRecoveryStartedAt=0L;
        enterTvImmersive();
        if(!isTv)checkPendingAppAuth();
        if(isTv&&webView!=null){
            webView.evaluateJavascript("if(typeof resumeTvPlayback==='function')resumeTvPlayback();if(typeof load==='function'&&!document.getElementById('playerView')?.classList.contains('open'))load();if(typeof refreshTvAuth==='function')refreshTvAuth(true)",null);
        }
        if(!BuildConfig.PLAY_STORE_BUILD&&pendingApkUri!=null){
            requestInstallOrOpen();
        }else if(!BuildConfig.PLAY_STORE_BUILD)checkForAppUpdate(true,false);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus){
        super.onWindowFocusChanged(hasFocus);
        if(hasFocus){
            enterTvImmersive();
            if(!BuildConfig.PLAY_STORE_BUILD&&pendingApkUri!=null)requestInstallOrOpen();
        }
    }
    private void hideCustomView(){
        if(customView==null)return;
        try{fullscreenContainer.removeView(customView);}catch(Exception ignored){}
        customView=null;
        if(customViewCallback!=null){try{customViewCallback.onCustomViewHidden();}catch(Exception ignored){}}
        customViewCallback=null;
        webView.setVisibility(View.VISIBLE);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event){
        if(isTv&&webView!=null){
            int code=event.getKeyCode();
            if((code==KeyEvent.KEYCODE_VOLUME_UP||code==KeyEvent.KEYCODE_VOLUME_DOWN||code==KeyEvent.KEYCODE_VOLUME_MUTE)
                &&event.getAction()==KeyEvent.ACTION_DOWN){
                AudioManager am=(AudioManager)getSystemService(Context.AUDIO_SERVICE);
                nativeAdMuted=false;
                try{if(nativeAdCover!=null)nativeAdCover.setVisibility(View.GONE);}catch(Exception ignored){}
                if(am!=null){
                    int before=0,after=0;
                    try{before=am.getStreamVolume(AudioManager.STREAM_MUSIC);}catch(Exception ignored){}
                    if(code==KeyEvent.KEYCODE_VOLUME_UP){
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC,AudioManager.ADJUST_RAISE,AudioManager.FLAG_SHOW_UI);
                    }else if(code==KeyEvent.KEYCODE_VOLUME_DOWN){
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC,AudioManager.ADJUST_LOWER,AudioManager.FLAG_SHOW_UI);
                    }else{
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC,AudioManager.ADJUST_TOGGLE_MUTE,AudioManager.FLAG_SHOW_UI);
                    }
                    try{after=am.getStreamVolume(AudioManager.STREAM_MUSIC);}catch(Exception ignored){}
                    if(nativeProbePlayer!=null){
                        try{
                            if(code==KeyEvent.KEYCODE_VOLUME_MUTE){
                                nativeProbePlayer.setVolume(nativeProbePlayer.getVolume()>0f?0f:1f);
                            }else if(after==before){
                                float step=0.08f;
                                float v=nativeProbePlayer.getVolume();
                                nativeProbePlayer.setVolume(Math.max(0f,Math.min(1f,v+(code==KeyEvent.KEYCODE_VOLUME_UP?step:-step))));
                            }else{
                                nativeProbePlayer.setVolume(1f);
                            }
                        }catch(Exception ignored){}
                    }
                }
                return true;
            }
            if(code==KeyEvent.KEYCODE_DPAD_CENTER||code==KeyEvent.KEYCODE_ENTER||
               code==KeyEvent.KEYCODE_DPAD_UP||code==KeyEvent.KEYCODE_DPAD_DOWN||
               code==KeyEvent.KEYCODE_DPAD_LEFT||code==KeyEvent.KEYCODE_DPAD_RIGHT){
                String launcherKey=code==KeyEvent.KEYCODE_DPAD_UP?"ArrowUp":
                    code==KeyEvent.KEYCODE_DPAD_DOWN?"ArrowDown":
                    code==KeyEvent.KEYCODE_DPAD_LEFT?"ArrowLeft":
                    code==KeyEvent.KEYCODE_DPAD_RIGHT?"ArrowRight":"Enter";
                if(event.getAction()==KeyEvent.ACTION_DOWN&&
                   (event.getRepeatCount()==0||
                    ((code!=KeyEvent.KEYCODE_DPAD_CENTER&&code!=KeyEvent.KEYCODE_ENTER)&&
                     event.getEventTime()-lastTvDpadDispatchAt>=25L))){
                    lastTvDpadDispatchAt=event.getEventTime();
                    webView.evaluateJavascript("window.abajTvDispatchKey&&window.abajTvDispatchKey('"+launcherKey+"')",null);
                }
                if(event.getAction()==KeyEvent.ACTION_UP&&(code==KeyEvent.KEYCODE_DPAD_CENTER||code==KeyEvent.KEYCODE_ENTER)){
                    webView.evaluateJavascript("if(typeof tvNativeOkUp==='function')tvNativeOkUp()",null);
                }
                return true;
            }
            if(code==KeyEvent.KEYCODE_DPAD_CENTER||code==KeyEvent.KEYCODE_ENTER){
                if(event.getAction()==KeyEvent.ACTION_DOWN){
                    if(event.getRepeatCount()==0){
                        webView.evaluateJavascript(
                            "(function(){var p=document.getElementById('playerView');"+
                            "if(p&&p.classList.contains('open')&&typeof tvNativeRemote==='function'){tvNativeRemote('ok');return;}"+
                            "if(typeof tvNativeOkDown==='function')tvNativeOkDown();else if(typeof tvNativeRemote==='function')tvNativeRemote('ok');})()",
                            null
                        );
                    }
                    return true;
                }
                if(event.getAction()==KeyEvent.ACTION_UP){
                    webView.evaluateJavascript(
                        "if(typeof tvNativeOkUp==='function')tvNativeOkUp()",
                        null
                    );
                    return true;
                }
            }
            if(event.getAction()==KeyEvent.ACTION_DOWN){
                if(code==KeyEvent.KEYCODE_BACK){
                    onBackPressed();
                    return true;
                }
                if(code==KeyEvent.KEYCODE_DPAD_UP||code==KeyEvent.KEYCODE_DPAD_DOWN||code==KeyEvent.KEYCODE_DPAD_LEFT||code==KeyEvent.KEYCODE_DPAD_RIGHT){
                    String action="";
                    if(code==KeyEvent.KEYCODE_DPAD_UP)action="up";
                    else if(code==KeyEvent.KEYCODE_DPAD_DOWN)action="down";
                    else if(code==KeyEvent.KEYCODE_DPAD_LEFT)action="left";
                    else action="right";
                    if(code==KeyEvent.KEYCODE_DPAD_LEFT||code==KeyEvent.KEYCODE_DPAD_RIGHT){
                        long now=System.currentTimeMillis();
                        if(now-lastTvChannelKeyAt<25L)return true;
                        lastTvChannelKeyAt=now;
                    }
                    webView.evaluateJavascript("if(typeof tvNativeRemote==='function')tvNativeRemote('"+action+"')",null);
                    return true;
                }
            if(code>=KeyEvent.KEYCODE_0&&code<=KeyEvent.KEYCODE_9){
                int digit=code-KeyEvent.KEYCODE_0;
                webView.evaluateJavascript("if(typeof tvTuneDigit==='function')tvTuneDigit('"+digit+"')",null);
                return true;
            }
            if(code==KeyEvent.KEYCODE_LAST_CHANNEL){
                webView.evaluateJavascript("if(typeof playPreviousChannel==='function')playPreviousChannel()",null);
                return true;
            }
            if(code==KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE||code==KeyEvent.KEYCODE_SPACE){
                webView.evaluateJavascript("if(typeof togglePlayerPlayback==='function')togglePlayerPlayback()",null);
                return true;
            }
            if(code==KeyEvent.KEYCODE_MEDIA_REWIND){
                webView.evaluateJavascript("if(typeof seekPlayerBy==='function')seekPlayerBy(-10)",null);
                return true;
            }
            if(code==KeyEvent.KEYCODE_MEDIA_FAST_FORWARD){
                webView.evaluateJavascript("if(typeof seekPlayerBy==='function')seekPlayerBy(10)",null);
                return true;
            }
            if(code==KeyEvent.KEYCODE_MEDIA_NEXT||code==KeyEvent.KEYCODE_CHANNEL_UP||code==KeyEvent.KEYCODE_PAGE_DOWN){
                webView.evaluateJavascript("if(typeof playNext==='function')playNext()",null);
                return true;
            }
            if(code==KeyEvent.KEYCODE_MEDIA_PREVIOUS||code==KeyEvent.KEYCODE_CHANNEL_DOWN||code==KeyEvent.KEYCODE_PAGE_UP){
                webView.evaluateJavascript("if(typeof playPrev==='function')playPrev()",null);
                return true;
            }
            if(code==KeyEvent.KEYCODE_MENU){
                webView.evaluateJavascript("(function(){var p=document.getElementById('playerView');if(p&&p.classList.contains('open')){if(typeof toggleTvRail==='function')toggleTvRail()}else if(typeof openTvSettings==='function'){openTvSettings()}})()",null);
                return true;
            }
            if(code==KeyEvent.KEYCODE_PROG_RED){
                webView.evaluateJavascript("if(typeof tvSetModeFilter==='function')tvSetModeFilter('all')",null);
                return true;
            }
            if(code==KeyEvent.KEYCODE_PROG_GREEN){
                webView.evaluateJavascript("if(typeof tvSetModeFilter==='function')tvSetModeFilter('fav')",null);
                return true;
            }
            if(code==KeyEvent.KEYCODE_PROG_YELLOW){
                webView.evaluateJavascript("if(typeof tvSetModeFilter==='function')tvSetModeFilter('recent')",null);
                return true;
            }
            if(code==KeyEvent.KEYCODE_PROG_BLUE||code==KeyEvent.KEYCODE_STAR){
                webView.evaluateJavascript("(function(){var p=document.getElementById('playerView');if(p&&p.classList.contains('open')){if(typeof tvToggleFavoriteCurrent==='function')tvToggleFavoriteCurrent()}else if(typeof tvSetModeFilter==='function'){tvSetModeFilter('fav')}})()",null);
                return true;
            }
            if(code==KeyEvent.KEYCODE_GUIDE){
                webView.evaluateJavascript("if(typeof toggleTvGuide==='function')toggleTvGuide()",null);
                return true;
            }
            if(code==KeyEvent.KEYCODE_SEARCH){
                webView.evaluateJavascript("if(typeof openTvSearch==='function')openTvSearch()",null);
                return true;
            }
            if(code==KeyEvent.KEYCODE_INFO){
                webView.evaluateJavascript("if(typeof tvTogglePlayerUi==='function')tvTogglePlayerUi()",null);
                return true;
            }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void openExternal(Uri uri){if(uri==null)return;try{String s=uri.getScheme()==null?"":uri.getScheme().toLowerCase(),h=uri.getHost()==null?"":uri.getHost().toLowerCase();if("tg".equals(s)||"t.me".equals(h)||"telegram.me".equals(h)){Intent t=new Intent(Intent.ACTION_VIEW,uri);t.setPackage("org.telegram.messenger");try{startActivity(t);return;}catch(Exception ignored){}}startActivity(new Intent(Intent.ACTION_VIEW,uri));}catch(Exception ignored){}}
    @Override protected void onDestroy(){stopMobileCinema();activityResumed=false;updateHandler.removeCallbacksAndMessages(null);try{adFrameExecutor.shutdown();}catch(Exception ignored){}try{tvWatchdogExecutor.shutdownNow();}catch(Exception ignored){}if(downloadReceiver!=null){try{unregisterReceiver(downloadReceiver);}catch(Exception ignored){}}stopNativeProbe(true);if(webView!=null)webView.destroy();super.onDestroy();}
    @Override public void onBackPressed(){
        if(mobileCinemaView!=null){stopMobileCinema();return;}
        if(customView!=null){hideCustomView();return;}
        if(isTv&&webView!=null){
            final boolean[] answered={false};
            updateHandler.postDelayed(()->{
                if(answered[0]||isFinishing())return;
                answered[0]=true;
                lastWebHeartbeatAt=System.currentTimeMillis();
                try{
                    webView.stopLoading();
                    loadOrAuthorize();
                }catch(Exception ignored){}
            },800L);
            webView.evaluateJavascript(
                "(function(){try{if(typeof window.abajStandaloneRemoteKey==='function'&&window.abajStandaloneRemoteKey('Back'))return true;return (typeof handleTvBack==='function')?handleTvBack():false}catch(e){return false}})()",
                value->{
                    if(answered[0])return;
                    answered[0]=true;
                    if("true".equals(value)){
                        lastTvBackAt=0L;
                        return;
                    }
                    long now=System.currentTimeMillis();
                    if(now-lastTvBackAt<=1500L){
                        finish();
                        return;
                    }
                    lastTvBackAt=now;
                    webView.evaluateJavascript("if(typeof showTvShortcut==='function')showTvShortcut('Нажмите Назад ещё раз для выхода')",null);
                }
            );
            return;
        }
        if(webView!=null){
            webView.evaluateJavascript(
                "(function(){try{if(typeof window.abajStandaloneRemoteKey==='function'&&window.abajStandaloneRemoteKey('Back'))return true;return (typeof handleAppBack==='function')?handleAppBack():false}catch(e){return false}})()",
                value->{
                    if("true".equals(value))return;
                    if(webView.canGoBack())webView.goBack();
                    else super.onBackPressed();
                }
            );
            return;
        }
        super.onBackPressed();
    }
}

