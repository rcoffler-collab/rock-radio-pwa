package br.com.anga.rockradio;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.session.MediaController;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSessionService;
import androidx.media3.session.SessionToken;
import com.google.common.util.concurrent.ListenableFuture;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Native client: catalogue from the existing site, audio owned by a MediaSessionService. */
@UnstableApi
public final class MainActivity extends Activity {
    private static final String WEB = "https://rock-radio-pwa.netlify.app/";
    private static final String PREFS = "rock_native";
    private static final int BG=0xff10120f, PANEL=0xff191d16, TEXT=0xfff5f6ed, MUTED=0xffa8b79a;
    private final Handler ui=new Handler(Looper.getMainLooper());
    private final ExecutorService io=Executors.newSingleThreadExecutor();
    private final Map<String,List<Track>> catalogs=new HashMap<>();
    private final List<Track> visible=new ArrayList<>();
    private MediaController controller;
    private ListenableFuture<MediaController> future;
    private SharedPreferences prefs;
    private LinearLayout root,playerPanel;
    private Button verbus,crab,refresh,play,previous,next,shuffle,repeat,favorite,mute,onlyFavorites;
    private TextView status,title,artist,clock,count,volumeLabel;
    private SeekBar seek,volume;
    private EditText search;
    private ListView list;
    private String station="verbus";
    private boolean seeking,loading,favoritesOnly,started,destroyed;
    private long lastFetch;
    private float lastAudible=.75f;
    private Set<String> favorites=new HashSet<>();
    private final Runnable ticker=new Runnable(){public void run(){if(!started)return;updatePlayer();ui.postDelayed(this,500);}};
    private final Player.Listener listener=new Player.Listener(){
        @Override public void onEvents(@NonNull Player p,@NonNull Player.Events events){
            String current=stationOf(p.getCurrentMediaItem());
            if(current!=null&&!current.equals(station)){station=current;refreshList();}
            updatePlayer();
        }
    };

    static SharedPreferences preferences(Context c){return c.getSharedPreferences(PREFS,MODE_PRIVATE);}
    static String stationOf(MediaItem item){
        if(item==null)return null;
        String id=item.mediaId;
        return id.startsWith("verbus:")?"verbus":id.startsWith("crab:")?"crab":null;
    }
    static void savePlayback(Context c,Player p){
        MediaItem item=p.getCurrentMediaItem(); String s=stationOf(item);
        if(s==null)return;
        long pos=Math.max(0,p.getCurrentPosition());
        if(p.getPlaybackState()==Player.STATE_ENDED)pos=0;
        preferences(c).edit().putString("station",s).putString("item_"+s,item.mediaId)
            .putLong("pos_"+s,pos).putFloat("volume",p.getVolume())
            .putBoolean("shuffle",p.getShuffleModeEnabled()).putInt("repeat",p.getRepeatMode()).apply();
    }

    /** This service owns the player; closing the Activity does not close the player. */
    public static final class PlaybackService extends MediaSessionService {
        private ExoPlayer player;
        private MediaSession session;
        private final Handler handler=new Handler(Looper.getMainLooper());
        private Runnable retry;
        private int retries=0,failedTracks=0;
        private final Runnable persist=new Runnable(){public void run(){if(player!=null){savePlayback(PlaybackService.this,player);handler.postDelayed(this,5000);}}};

        @Override public void onCreate(){
            super.onCreate();
            SharedPreferences p=preferences(this);
            player=new ExoPlayer.Builder(this).build();
            player.setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),true);
            player.setHandleAudioBecomingNoisy(true);
            // Hold CPU/Wi-Fi wake locks only when the player needs them.
            player.setWakeMode(C.WAKE_MODE_NETWORK);
            player.setVolume(Math.max(0f,Math.min(1f,p.getFloat("volume",.75f))));
            player.setShuffleModeEnabled(p.getBoolean("shuffle",false));
            player.setRepeatMode(p.getInt("repeat",Player.REPEAT_MODE_ALL));
            Intent reopen=new Intent(this,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pending=PendingIntent.getActivity(this,0,reopen,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
            session=new MediaSession.Builder(this,player).setSessionActivity(pending).build();
            player.addListener(new Player.Listener(){
                @Override public void onMediaItemTransition(MediaItem item,int reason){cancelRetry();retries=0;savePlayback(PlaybackService.this,player);}
                @Override public void onPlayWhenReadyChanged(boolean ready,int reason){if(!ready)cancelRetry();savePlayback(PlaybackService.this,player);}
                @Override public void onIsPlayingChanged(boolean playing){if(playing)failedTracks=0;savePlayback(PlaybackService.this,player);}
                @Override public void onPlayerError(@NonNull PlaybackException error){
                    savePlayback(PlaybackService.this,player);
                    if(!player.getPlayWhenReady())return;
                    int code=error.errorCode;
                    if(code<2000||code>=3000)return;
                    MediaItem item=player.getCurrentMediaItem();
                    if(item==null)return;
                    final String id=item.mediaId;
                    cancelRetry();
                    if(retries++<2){
                        retry=()->{retry=null;if(stillWanted(id)){player.prepare();player.play();}};
                        handler.postDelayed(retry,2000L*retries);
                    }else if(++failedTracks<=3&&player.getMediaItemCount()>1&&player.hasNextMediaItem()){
                        retry=()->{retry=null;if(stillWanted(id)){player.seekToNextMediaItem();player.prepare();player.play();}};
                        handler.postDelayed(retry,1500);
                    }
                }
            });
            handler.post(persist);
        }
        private boolean stillWanted(String id){return player!=null&&player.getPlayWhenReady()&&player.getCurrentMediaItem()!=null&&id.equals(player.getCurrentMediaItem().mediaId);}
        private void cancelRetry(){if(retry!=null){handler.removeCallbacks(retry);retry=null;}}
        @Override public MediaSession onGetSession(@NonNull MediaSession.ControllerInfo info){return session;}
        @Override public void onTaskRemoved(Intent rootIntent){
            // Keep the foreground service alive for playback/buffering.
            if(player==null||!player.getPlayWhenReady()||player.getMediaItemCount()==0||player.getPlaybackState()==Player.STATE_ENDED)stopSelf();
        }
        @Override public void onDestroy(){
            handler.removeCallbacksAndMessages(null);
            if(player!=null){savePlayback(this,player);player.release();player=null;}
            if(session!=null){session.release();session=null;}
            super.onDestroy();
        }
    }

    private static final class Track{
        final String station,file,title,artist,album,base;
        Track(String station,String file,String title,String artist,String album,String base){
            this.station=station;this.file=file;this.title=title;this.artist=artist;this.album=album;this.base=base;
        }
        String id(){return station+":"+file;}
        MediaItem mediaItem(){
            Uri.Builder uri=Uri.parse(base).buildUpon().appendPath(station);
            for(String part:file.split("/"))uri.appendPath(part);
            return new MediaItem.Builder().setMediaId(id()).setUri(uri.build())
                .setMediaMetadata(new MediaMetadata.Builder().setTitle(title).setArtist(artist)
                    .setAlbumTitle(album.isEmpty()?(station.equals("crab")?"Crab Rock Radio":"Verbus Rock"):album).build()).build();
        }
    }
    private static final class CatalogResult{
        Map<String,List<Track>> tracks=new HashMap<>();
        boolean online;
    }
    private static String read(InputStream in)throws Exception{
        try(InputStream source=in;ByteArrayOutputStream out=new ByteArrayOutputStream()){
            byte[] buffer=new byte[16384]; int n,total=0;
            while((n=source.read(buffer))!=-1){total+=n;if(total>24*1024*1024)throw new IllegalArgumentException("Catálogo muito grande");out.write(buffer,0,n);}
            return new String(out.toByteArray(),StandardCharsets.UTF_8);
        }
    }
    private String fetch(String address)throws Exception{
        URL url=new URL(address);
        if(!"https".equalsIgnoreCase(url.getProtocol()))throw new IllegalArgumentException("HTTPS necessário");
        HttpURLConnection c=(HttpURLConnection)url.openConnection();
        c.setConnectTimeout(8000);c.setReadTimeout(12000);c.setUseCaches(false);
        c.setRequestProperty("Cache-Control","no-cache");
        try{
            if(c.getResponseCode()!=200)throw new IllegalStateException("HTTP "+c.getResponseCode());
            if(!"https".equalsIgnoreCase(c.getURL().getProtocol()))throw new IllegalStateException("HTTPS necessário");
            return read(c.getInputStream());
        }finally{c.disconnect();}
    }
    private JSONObject jsCatalog(String js)throws Exception{
        String marker="window.ROCK_CATALOGS=";int i=js.indexOf(marker);
        if(i<0)throw new IllegalArgumentException("Catálogo inválido");
        return (JSONObject)new JSONTokener(js.substring(i+marker.length()).trim()).nextValue();
    }
    private List<Track> parse(String station,JSONArray entries,String base){
        List<Track> result=new ArrayList<>();Set<String> seen=new HashSet<>();
        if(entries==null)return result;
        for(int i=0;i<entries.length();i++){
            JSONObject o=entries.optJSONObject(i);if(o==null)continue;
            String f=o.optString("file","");
            if(!f.toLowerCase(Locale.ROOT).endsWith(".mp3")||f.startsWith("/")||!seen.add(f))continue;
            boolean valid=true;for(String part:f.split("/"))if(part.equals(".")||part.equals("..")||part.isEmpty())valid=false;
            if(!valid)continue;
            String name=f.substring(f.lastIndexOf('/')+1,f.length()-4);
            int cut=name.lastIndexOf(" - ");
            String t=cut>0?name.substring(0,cut):name,a=cut>0?name.substring(cut+3):"Artista não informado";
            result.add(new Track(station,f,o.optString("title",t),o.optString("artist",a),o.optString("album",""),base));
        }return result;
    }
    private CatalogResult getCatalogs()throws Exception{
        // Embedded fallback has no audio, just the current list and config.
        JSONObject config=new JSONObject(read(getAssets().open("radio-config.json")));
        JSONObject data=jsCatalog(read(getAssets().open("catalogs.js")));
        CatalogResult result=new CatalogResult();
        try{config=new JSONObject(fetch(WEB+"radio-config.json"));}catch(Exception ignored){}
        try{data=jsCatalog(fetch(WEB+"catalogos/catalogs.js"));result.online=true;}catch(Exception ignored){}
        String base=config.optString("storageBaseUrl","");
        Uri parsed=Uri.parse(base);
        if(!"https".equalsIgnoreCase(parsed.getScheme())||parsed.getHost()==null)throw new IllegalArgumentException("Endereço de músicas inválido");
        // Match the web version: prefer per-station JSON when enabled by its config.
        for(String s:new String[]{"verbus","crab"}){
            List<Track> tracks=parse(s,data.optJSONArray(s),base);
            if(config.optBoolean("remoteCatalogs",false)){
                try{
                    String address=Uri.parse(base).buildUpon().appendPath(s).appendPath(s+".json").toString();
                    JSONObject remote=new JSONObject(fetch(address));List<Track> updated=parse(s,remote.optJSONArray("tracks"),base);
                    if(!updated.isEmpty()){tracks=updated;result.online=true;}
                }catch(Exception ignored){}
            }
            result.tracks.put(s,tracks);
        }
        return result;
    }

    @Override public void onCreate(Bundle saved){
        super.onCreate(saved);
        prefs=preferences(this);station=prefs.getString("station","verbus");
        if(!station.equals("verbus")&&!station.equals("crab"))station="verbus";
        favorites=new HashSet<>(prefs.getStringSet("favorites",new HashSet<>()));
        buildUI();
    }
    @Override protected void onStart(){
        super.onStart();started=true;
        SessionToken token=new SessionToken(this,new ComponentName(this,PlaybackService.class));
        future=new MediaController.Builder(this,token).buildAsync();
        ListenableFuture<MediaController> request=future;
        request.addListener(()->{
            if(!started||future!=request)return;
            try{
                controller=request.get();controller.addListener(listener);
                String s=stationOf(controller.getCurrentMediaItem());if(s!=null)station=s;
                else ensureQueue();
                refreshList();updatePlayer();
            }catch(Exception ex){status.setText("Não foi possível abrir o serviço de áudio.");}
        },this::runOnUiThread);
        if(catalogs.isEmpty()||System.currentTimeMillis()-lastFetch>60000)loadCatalogs(false);
        ui.removeCallbacks(ticker);ui.post(ticker);
    }
    @Override protected void onStop(){
        started=false;ui.removeCallbacks(ticker);
        if(controller!=null){savePlayback(this,controller);controller.removeListener(listener);}
        if(future!=null)MediaController.releaseFuture(future);
        future=null;controller=null;super.onStop();
    }
    @Override protected void onDestroy(){destroyed=true;io.shutdownNow();super.onDestroy();}
    private void loadCatalogs(boolean force){
        if(loading)return;
        loading=true;refresh.setEnabled(false);status.setText("Atualizando catálogo…");
        io.execute(()->{
            try{
                CatalogResult result=getCatalogs();
                runOnUiThread(()->{
                    if(destroyed)return;
                    catalogs.clear();catalogs.putAll(result.tracks);lastFetch=System.currentTimeMillis();
                    loading=false;refresh.setEnabled(true);status.setText(result.online?"Catálogo atualizado":"Catálogo salvo · conexão indisponível");
                    ensureQueue();refreshList();updatePlayer();
                });
            }catch(Exception error){
                runOnUiThread(()->{if(!destroyed){loading=false;refresh.setEnabled(true);status.setText("Não foi possível atualizar. Tente novamente.");}});
            }
        });
    }
    private List<Track> tracks(){return catalogs.getOrDefault(station,new ArrayList<>());}
    private void ensureQueue(){if(controller!=null&&controller.getMediaItemCount()==0&&!tracks().isEmpty())setQueue(null,false);}
    private void setQueue(Track target,boolean start){
        if(controller==null||tracks().isEmpty())return;
        List<Track> tracks=tracks();List<MediaItem> items=new ArrayList<>();
        String wanted=target!=null?target.id():prefs.getString("item_"+station,"");
        int index=0; boolean found=false;
        for(int i=0;i<tracks.size();i++){Track track=tracks.get(i);items.add(track.mediaItem());if(wanted.equals(track.id())){index=i;found=true;}}
        long pos=target==null&&found?Math.max(0,prefs.getLong("pos_"+station,0)):0;
        controller.setMediaItems(items,index,pos);
        controller.prepare();
        if(start)controller.play();else controller.pause();
        refreshList();updatePlayer();
    }
    private void switchStation(String nextStation){
        if(station.equals(nextStation))return;
        boolean playing=controller!=null&&controller.getPlayWhenReady();
        if(controller!=null)savePlayback(this,controller);
        station=nextStation;favoritesOnly=false;search.setText("");prefs.edit().putString("station",station).apply();
        if(!tracks().isEmpty())setQueue(null,playing);
        refreshList();
    }
    private void choose(Track track){
        if(controller==null)return;
        MediaItem current=controller.getCurrentMediaItem();
        if(current!=null&&current.mediaId.equals(track.id()))togglePlay();else setQueue(track,true);
    }
    private static String normalize(String value){return Normalizer.normalize(value,Normalizer.Form.NFD).replaceAll("\\p{M}+","").toLowerCase(Locale.ROOT);}
    private void refreshList(){
        if(list==null)return;
        int accent=accent();
        styleStation(verbus,"verbus".equals(station));styleStation(crab,"crab".equals(station));
        onlyFavorites.setText(favoritesOnly?"♥ Favoritas":"♡ Favoritas");
        onlyFavorites.setTextColor(favoritesOnly?accent:MUTED);
        String q=normalize(search.getText().toString().trim());
        visible.clear();
        for(Track t:tracks()){
            if((!favoritesOnly||favorites.contains(t.id()))&&(q.isEmpty()||normalize(t.title+" "+t.artist+" "+t.album).contains(q)))visible.add(t);
        }
        count.setText(visible.size()+" faixas · "+(station.equals("crab")?"Crab Rock Radio":"Verbus Rock"));
        List<String> labels=new ArrayList<>();
        for(Track t:visible)labels.add((favorites.contains(t.id())?"♥  ":"")+t.title+"\n"+t.artist);
        list.setAdapter(new ArrayAdapter<String>(this,android.R.layout.simple_list_item_1,labels){
            @NonNull @Override public View getView(int position,View convert,ViewGroup parent){
                TextView text=(TextView)super.getView(position,convert,parent);
                text.setTextColor(TEXT);text.setTextSize(15);text.setPadding(dp(12),dp(10),dp(12),dp(10));text.setMinHeight(dp(64));
                MediaItem cur=controller==null?null:controller.getCurrentMediaItem();
                text.setBackgroundColor(cur!=null&&position<visible.size()&&cur.mediaId.equals(visible.get(position).id())?0xff2c3520:BG);
                return text;
            }
        });
    }
    private void togglePlay(){
        if(controller==null)return;
        if(controller.getPlayWhenReady()){controller.pause();return;}
        ensureQueue();if(controller.getMediaItemCount()==0)return;
        if(controller.getPlaybackState()==Player.STATE_IDLE)controller.prepare();
        if(controller.getPlaybackState()==Player.STATE_ENDED)controller.seekToDefaultPosition(0);
        controller.play();
    }
    private void toggleFavorite(){
        if(controller==null||controller.getCurrentMediaItem()==null)return;
        String id=controller.getCurrentMediaItem().mediaId;
        if(!favorites.add(id))favorites.remove(id);
        prefs.edit().putStringSet("favorites",new HashSet<>(favorites)).apply();refreshList();updatePlayer();
    }
    private void updatePlayer(){
        if(controller==null)return;
        MediaItem item=controller.getCurrentMediaItem();
        MediaMetadata m=controller.getMediaMetadata();
        title.setText(item==null?"Escolha a sua música":(m.title==null?"Música":m.title));
        artist.setText(item==null?"Verbus & Crab":(m.artist==null?"":m.artist));
        boolean waiting=controller.getPlayWhenReady()&&controller.getPlaybackState()==Player.STATE_BUFFERING;
        play.setText(controller.getPlayWhenReady()?"Ⅱ":"▶");
        play.setContentDescription(controller.getPlayWhenReady()?"Pausar":"Reproduzir");
        int accent=accent();play.setTextColor(BG);play.setBackground(round(accent,24));
        favorite.setText(item!=null&&favorites.contains(item.mediaId)?"♥":"♡");
        favorite.setTextColor(item!=null&&favorites.contains(item.mediaId)?accent:MUTED);
        shuffle.setTextColor(controller.getShuffleModeEnabled()?accent:MUTED);
        repeat.setText(controller.getRepeatMode()==Player.REPEAT_MODE_ONE?"Repetir 1":"Repetir tudo");
        repeat.setTextColor(controller.getRepeatMode()!=Player.REPEAT_MODE_OFF?accent:MUTED);
        long duration=controller.getDuration(),pos=Math.max(0,controller.getCurrentPosition());
        seek.setEnabled(duration>0);
        if(!seeking)seek.setProgress(duration>0?(int)Math.min(1000,pos*1000/duration):0);
        clock.setText(time(pos)+" / "+time(duration)+(waiting?" · Carregando…":controller.getPlayerError()!=null?" · Reconectando…":""));
        float v=controller.getVolume();if(v>0)lastAudible=v;
        int percent=Math.round(v*100);if(volume.getProgress()!=percent)volume.setProgress(percent);
        volumeLabel.setText("Volume "+percent+"%");
        mute.setText(v==0?"Ativar som":"Silenciar");
    }
    private static String time(long ms){if(ms<0)return "0:00";long s=ms/1000;return String.format(Locale.ROOT,"%d:%02d",s/60,s%60);}
    private int accent(){return station.equals("crab")?0xffff9a83:0xffd4fb63;}
    private int dp(float n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private GradientDrawable round(int color,int radius){GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(radius));return d;}
    private TextView text(String s,int size,int color,boolean bold){
        TextView t=new TextView(this);t.setText(s);t.setTextSize(size);t.setTextColor(color);if(bold)t.setTypeface(Typeface.DEFAULT,Typeface.BOLD);return t;
    }
    private Button button(String label){
        Button b=new Button(this);b.setText(label);b.setAllCaps(false);b.setTextSize(13);b.setTextColor(TEXT);b.setMinWidth(0);b.setMinimumWidth(0);
        b.setMinimumHeight(dp(44));b.setPadding(dp(6),dp(4),dp(6),dp(4));b.setBackground(round(PANEL,9));return b;
    }
    private LinearLayout row(){LinearLayout l=new LinearLayout(this);l.setGravity(Gravity.CENTER_VERTICAL);l.setOrientation(LinearLayout.HORIZONTAL);return l;}
    private void weight(LinearLayout row,View v,int margin){LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,dp(44),1);p.setMargins(dp(margin),0,dp(margin),0);row.addView(v,p);}
    private void styleStation(Button b,boolean selected){b.setBackground(round(selected?accent():PANEL,8));b.setTextColor(selected?BG:TEXT);}
    private void buildUI(){
        getWindow().setStatusBarColor(BG);getWindow().setNavigationBarColor(BG);
        root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);root.setBackgroundColor(BG);root.setPadding(dp(14),dp(10),dp(14),dp(10));
        root.setOnApplyWindowInsetsListener((view,insets)->{
            int left=0,top=0,right=0,bottom=0;
            if(Build.VERSION.SDK_INT>=30){android.graphics.Insets x=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());left=x.left;top=x.top;right=x.right;bottom=x.bottom;}
            else{left=insets.getSystemWindowInsetLeft();top=insets.getSystemWindowInsetTop();right=insets.getSystemWindowInsetRight();bottom=insets.getSystemWindowInsetBottom();}
            view.setPadding(dp(14)+left,dp(10)+top,dp(14)+right,dp(10)+bottom);return insets;
        });
        setContentView(root);root.requestApplyInsets();
        LinearLayout top=row();TextView logo=text("ROCK RÁDIO.",24,TEXT,true);top.addView(logo,new LinearLayout.LayoutParams(0,dp(44),1));
        refresh=button("Atualizar ↻");top.addView(refresh,new LinearLayout.LayoutParams(dp(108),dp(44)));refresh.setOnClickListener(v->loadCatalogs(true));root.addView(top);
        status=text("Preparando catálogo…",11,MUTED,false);root.addView(status);
        LinearLayout stations=row();verbus=button("Verbus Rock");crab=button("Crab Rock Radio");weight(stations,verbus,2);weight(stations,crab,2);
        LinearLayout.LayoutParams st=new LinearLayout.LayoutParams(-1,-2);st.topMargin=dp(10);root.addView(stations,st);
        verbus.setOnClickListener(v->switchStation("verbus"));crab.setOnClickListener(v->switchStation("crab"));
        LinearLayout filters=row();search=new EditText(this);search.setSingleLine();search.setHint("Buscar música ou artista");search.setTextSize(14);search.setTextColor(TEXT);search.setHintTextColor(MUTED);search.setPadding(dp(12),0,dp(8),0);search.setBackground(round(PANEL,8));
        filters.addView(search,new LinearLayout.LayoutParams(0,dp(44),1));onlyFavorites=button("♡ Favoritas");filters.addView(onlyFavorites,new LinearLayout.LayoutParams(dp(98),dp(44)));
        LinearLayout.LayoutParams fl=new LinearLayout.LayoutParams(-1,-2);fl.topMargin=dp(8);root.addView(filters,fl);
        search.addTextChangedListener(new TextWatcher(){public void beforeTextChanged(CharSequence s,int start,int count,int after){}public void onTextChanged(CharSequence s,int start,int before,int count){refreshList();}public void afterTextChanged(Editable e){}});
        onlyFavorites.setOnClickListener(v->{favoritesOnly=!favoritesOnly;refreshList();});
        count=text("",11,MUTED,false);count.setPadding(0,dp(7),0,dp(5));root.addView(count);
        list=new ListView(this);list.setDivider(new android.graphics.drawable.ColorDrawable(0xff292e23));list.setDividerHeight(dp(1));root.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        list.setOnItemClickListener((parent,view,pos,id)->{if(pos<visible.size())choose(visible.get(pos));});
        playerPanel=new LinearLayout(this);playerPanel.setOrientation(LinearLayout.VERTICAL);playerPanel.setBackground(round(PANEL,13));playerPanel.setPadding(dp(13),dp(9),dp(13),dp(8));root.addView(playerPanel);
        LinearLayout now=row();LinearLayout info=new LinearLayout(this);info.setOrientation(LinearLayout.VERTICAL);
        title=text("Escolha a sua música",17,TEXT,true);title.setSingleLine();title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        artist=text("Sua próxima favorita está aqui.",12,MUTED,false);artist.setSingleLine();artist.setEllipsize(android.text.TextUtils.TruncateAt.END);
        info.addView(title);info.addView(artist);now.addView(info,new LinearLayout.LayoutParams(0,-2,1));favorite=button("♡");favorite.setTextSize(24);favorite.setContentDescription("Favoritar música atual");now.addView(favorite,new LinearLayout.LayoutParams(dp(48),dp(44)));favorite.setOnClickListener(v->toggleFavorite());playerPanel.addView(now);
        seek=new SeekBar(this);seek.setMax(1000);seek.setContentDescription("Posição da música");playerPanel.addView(seek,new LinearLayout.LayoutParams(-1,dp(34)));
        clock=text("0:00 / 0:00",11,MUTED,false);clock.setGravity(Gravity.CENTER);playerPanel.addView(clock);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){public void onProgressChanged(SeekBar b,int p,boolean from){}public void onStartTrackingTouch(SeekBar b){seeking=true;}public void onStopTrackingTouch(SeekBar b){if(controller!=null&&controller.getDuration()>0)controller.seekTo(controller.getDuration()*b.getProgress()/1000);seeking=false;}});
        LinearLayout controls=row();previous=button("⏮");play=button("▶");next=button("⏭");
        previous.setTextSize(22);play.setTextSize(23);next.setTextSize(22);previous.setContentDescription("Música anterior");next.setContentDescription("Próxima música");
        weight(controls,previous,3);weight(controls,play,3);weight(controls,next,3);playerPanel.addView(controls);
        previous.setOnClickListener(v->{if(controller!=null){if(controller.getCurrentPosition()>3000)controller.seekTo(0);else controller.seekToPreviousMediaItem();}});
        play.setOnClickListener(v->togglePlay());next.setOnClickListener(v->{if(controller!=null)controller.seekToNextMediaItem();});
        LinearLayout modes=row();shuffle=button("Aleatório");repeat=button("Repetir tudo");weight(modes,shuffle,2);weight(modes,repeat,2);playerPanel.addView(modes);
        shuffle.setOnClickListener(v->{if(controller!=null)controller.setShuffleModeEnabled(!controller.getShuffleModeEnabled());});
        repeat.setOnClickListener(v->{if(controller!=null)controller.setRepeatMode(controller.getRepeatMode()==Player.REPEAT_MODE_ONE?Player.REPEAT_MODE_ALL:Player.REPEAT_MODE_ONE);});
        LinearLayout volumeRow=row();volumeLabel=text("Volume 75%",11,MUTED,false);volumeRow.addView(volumeLabel,new LinearLayout.LayoutParams(dp(78),-2));
        volume=new SeekBar(this);volume.setMax(100);volume.setProgress(75);volume.setContentDescription("Volume da rádio");volumeRow.addView(volume,new LinearLayout.LayoutParams(0,dp(44),1));
        mute=button("Silenciar");volumeRow.addView(mute,new LinearLayout.LayoutParams(dp(81),dp(44)));playerPanel.addView(volumeRow);
        volume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){public void onProgressChanged(SeekBar b,int p,boolean from){if(from&&controller!=null)controller.setVolume(p/100f);}public void onStartTrackingTouch(SeekBar b){}public void onStopTrackingTouch(SeekBar b){}});
        mute.setOnClickListener(v->{if(controller!=null)controller.setVolume(controller.getVolume()==0?lastAudible:0);});
        styleStation(verbus,station.equals("verbus"));styleStation(crab,station.equals("crab"));
        play.setBackground(round(accent(),24));play.setTextColor(BG);
    }
}
