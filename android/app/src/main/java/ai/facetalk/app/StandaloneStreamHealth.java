package ai.facetalk.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Locale;

final class StandaloneStreamHealth {
    private static final int MANIFEST_LIMIT=128*1024, SAMPLE_LIMIT=4096;
    interface Reader { Reply read(URL url, int limit, long end) throws IOException; }
    static final class Reply {
        final URL url; final byte[] bytes;
        Reply(URL url, byte[] bytes){this.url=url;this.bytes=bytes;}
    }

    static boolean check(String raw) {
        try {
            final long deadline=System.nanoTime()+10_000_000_000L;
            return check(new URL(raw),(url,limit,end)->readPublic(url,limit,end,deadline));
        } catch(Exception ignored){return false;}
    }

    static boolean check(URL start, Reader reader) throws IOException {
        URL u=start;
        for(int depth=0;depth<3;depth++){
            Reply response=reader.read(u,MANIFEST_LIMIT,-1);
            String doc=new String(response.bytes,StandardCharsets.UTF_8).replaceFirst("^\uFEFF","").trim();
            if(!doc.startsWith("#EXTM3U\n")&&!doc.startsWith("#EXTM3U\r\n"))return false;
            String[] lines=doc.split("\\r?\\n");
            String variant=null;
            long best=Long.MAX_VALUE;
            boolean sawVariants=false, segmentNext=false;
            ArrayList<String> segments=new ArrayList<>();
            for(int i=1;i<lines.length;i++){
                String line=lines[i].trim();
                if(line.startsWith("#EXT-X-BYTERANGE:"))return false;
                if(line.startsWith("#EXT-X-KEY:")&&!line.substring(11).startsWith("METHOD=NONE"))return false;
                if(line.startsWith("#EXT-X-STREAM-INF:")&&i+1<lines.length){
                    sawVariants=true;
                    String next=lines[i+1].trim();
                    if(next.isEmpty()||next.startsWith("#"))continue;
                    String upper=line.toUpperCase(Locale.ROOT);
                    if(upper.contains("CODECS=")&&!upper.contains("RESOLUTION=")&&
                            !upper.contains("AVC1")&&!upper.contains("HEV1")&&!upper.contains("HVC1")&&
                            !upper.contains("AV01")&&!upper.contains("VP09"))continue;
                    java.util.regex.Matcher m=java.util.regex.Pattern.compile("(?:[:,])BANDWIDTH=(\\d+)").matcher(upper);
                    long score=m.find()?Long.parseLong(m.group(1)):1_000_000L;
                    if(variant==null||score<best){variant=next;best=score;}
                }else if(line.startsWith("#EXTINF:")){
                    segmentNext=true;
                }else if(!line.isEmpty()&&!line.startsWith("#")&&segmentNext){
                    segments.add(line);
                    segmentNext=false;
                }
            }
            if(sawVariants){
                if(variant==null)return false;
                u=new URL(response.url,variant);
                continue;
            }
            if(segments.isEmpty())return false;
            URL segment=new URL(response.url,segments.get(Math.max(0,segments.size()-2)));
            return looksLikeMedia(reader.read(segment,SAMPLE_LIMIT,SAMPLE_LIMIT-1).bytes);
        }
        return false;
    }

    private static boolean looksLikeMedia(byte[] bytes) {
        if(bytes.length<384)return false;
        for(int i=0;i<Math.min(188,bytes.length-376);i++)
            if(bytes[i]==0x47&&bytes[i+188]==0x47&&bytes[i+376]==0x47)return true;
        String boxes=new String(bytes,0,Math.min(128,bytes.length),StandardCharsets.ISO_8859_1);
        return boxes.startsWith("styp",4)||boxes.startsWith("moof",4)||
               (boxes.startsWith("sidx",4)&&boxes.contains("moof"))||
               (boxes.startsWith("emsg",4)&&boxes.contains("moof"));
    }

    private static void requirePublic(URL url) throws IOException {
        String scheme=url.getProtocol();
        int port=url.getPort();
        if(!("http".equals(scheme)||"https".equals(scheme))||
                (port!=-1&&port!=url.getDefaultPort())||url.getUserInfo()!=null||
                url.getHost().isEmpty()||url.toString().length()>2200)throw new IOException("unsupported address");
        for(InetAddress ip:InetAddress.getAllByName(url.getHost())){
            byte[] a=ip.getAddress();
            int x=a[0]&255,y=a[1]&255;
            if(ip.isAnyLocalAddress()||ip.isLoopbackAddress()||ip.isLinkLocalAddress()||
               ip.isSiteLocalAddress()||ip.isMulticastAddress()||
               (a.length==4&&(x==0||x>=224||(x==100&&y>=64&&y<=127)||
                 (x==198&&(y==18||y==19))))||
               (a.length==16&&((x&254)==252)))throw new IOException("non-public address");
        }
    }

    private static Reply readPublic(URL url,int limit,long end,long deadline) throws IOException {
        for(int redirects=0;redirects<3;redirects++){
            requirePublic(url);
            long remaining=(deadline-System.nanoTime())/1_000_000L;
            if(remaining<100)throw new IOException("deadline");
            int timeout=(int)Math.min(3500L,remaining);
            HttpURLConnection conn=(HttpURLConnection)url.openConnection();
            try{
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(timeout);
                conn.setReadTimeout(timeout);
                conn.setRequestProperty("User-Agent","AbajTV-Standalone/1.0");
                conn.setRequestProperty("Accept-Encoding","identity");
                if(end>=0)conn.setRequestProperty("Range","bytes=0-"+end);
                int status=conn.getResponseCode();
                if(status==301||status==302||status==303||status==307||status==308){
                    String location=conn.getHeaderField("Location");
                    if(location==null)throw new IOException("missing redirect");
                    URL next=new URL(url,location);
                    if("https".equals(url.getProtocol())&&!"https".equals(next.getProtocol()))
                        throw new IOException("insecure redirect");
                    url=next;
                    continue;
                }
                if(status!=200&&status!=206)throw new IOException("HTTP "+status);
                try(InputStream in=conn.getInputStream(); ByteArrayOutputStream bytes=new ByteArrayOutputStream()){
                    byte[] b=new byte[Math.min(limit,4096)];
                    while(bytes.size()<limit&&System.nanoTime()<deadline){
                        int n=in.read(b,0,Math.min(b.length,limit-bytes.size()));
                        if(n<0)break;
                        if(n>0)bytes.write(b,0,n);
                    }
                    if(System.nanoTime()>=deadline||(end<0&&bytes.size()>=limit))throw new IOException("limit");
                    return new Reply(url,bytes.toByteArray());
                }
            }finally{conn.disconnect();}
        }
        throw new IOException("redirect limit");
    }
}
