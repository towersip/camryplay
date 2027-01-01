package com.camry.play;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Looper;
import android.view.KeyEvent;

import java.lang.ref.WeakReference;
import java.util.HashMap;

import jp.pioneer.ceam.DataManager.DataManager;
import jp.pioneer.ceam.KeyManager.KeyManagerController;
import jp.pioneer.ceam.KeyManager.KeyManagerListener;
import jp.pioneer.ceam.MediaManager.MediaController;
import jp.pioneer.ceam.MediaManager.MediaListener;
import jp.pioneer.ceam.MeterService.MeterAudioIQTInfo;
import jp.pioneer.ceam.MeterService.MeterNaviInfo;
import jp.pioneer.ceam.MeterService.MeterServiceController;
import jp.pioneer.ceam.MeterService.MeterServiceListener;
import jp.pioneer.ceam.handler.GpsChipsController;
import jp.pioneer.ceam.handler.GpsChipsListener;
import jp.pioneer.ceam.widget.MiscManager.MiscController;
import jp.pioneer.ceam.widget.MiscManager.MiscManagerListener;
import jp.pioneer.ceam.widget.SettingServer.SettingServerController;

/**
 * 对车机系统自带类库的调用，全在这一个文件里：仪表和 HUD、昼夜、车速脉冲、方向盘语音键和电话键、音源和麦克风。
 *
 * 这些类在车机的启动类路径里，安装包里没有。类不在、它要的本地库加载不了，第一次用到时会抛错，
 * 所以每个 open 都可能抛 Throwable，由 [Car] 接住并记下原因。只在 [Car] 的线程上用。
 *
 * 用 Java 写是因为取昼夜的那个接口把结果写进传进去的 Integer 对象里：必须传一个新建的对象。
 * 换成 Kotlin 的 Int 会被装箱成系统缓存里共用的那个对象，改它等于改了全进程的这个数。
 */
final class Pioneer {
    interface Events {
        /** 车灯变了。[night] 是现在是不是黑夜。 */
        void night(boolean night);

        /** 车速，km/h。 */
        void speed(int kmh);

        /** 陀螺仪，1 秒 10 次。[rate] 是每秒往右转多少度，[ms] 是离上一次多久。 */
        void gyro(float rate, int ms);

        /** 仪表服务要各家把导航信息重发一遍。 */
        void meterAsks();

        /** 仪表来要曲目（[source] 是 false）或者音源（true）。 */
        void meterAsksTrack(boolean source);

        /** 车机的音源换了。 */
        void source();

        /** 用户在仪表上或者按 MODE 键切到了爱趣听。我们自己切的不算。 */
        void flowPicked();

        /** 方向盘语音键按下、松开。返回 true 是我们接了，原厂不再处理。系统等着这个结果，不能慢。 */
        boolean voice(boolean down);

        /** 方向盘电话键按下、松开。返回值和 [voice] 一样。 */
        boolean phone(boolean down);

        /** 方向盘 MODE 键按下。返回 true 是拦下了，连同它的重复和松开，原厂不再切音源。 */
        boolean mode();

        /** 按下了一个我们不接的键，照旧归原厂。 */
        void otherKey(int code);
    }

    /** 爱趣听的音源编号：投屏的音乐从这里出声。 */
    static final int MEDIA_SOURCE = 300;
    /** 原厂蓝牙音乐的音源编号。 */
    static final int BLUETOOTH_SOURCE = 205;
    private static final int FRONT = 1;       // 前排
    private static final int USABLE = 3;      // 音源的状态：能用

    private MeterServiceController meter;
    private SettingServerController setting;
    private MeterServiceListener meterListener;
    private WeakReference<MeterServiceListener> meterRef;
    private MeterNaviInfo navi;
    private MeterAudioIQTInfo track;

    private MiscController misc;
    // 监听器自己拿着：车机那边只存弱引用，我们不拿着它就被回收了
    private MiscManagerListener miscListener;
    private WeakReference<MiscManagerListener> miscRef;
    private GpsChipsListener speedListener;
    private WeakReference<GpsChipsListener> speedRef;
    private GpsChipsListener gyroListener;
    private WeakReference<GpsChipsListener> gyroRef;
    private MediaController media;
    private MediaListener mediaListener;
    private WeakReference<MediaListener> mediaRef;
    private KeyManagerListener keyListener;
    private WeakReference<KeyManagerListener> keyRef;

    // ---------------------------------------------------------------- 仪表、HUD

    void openMeter() {
        setting = SettingServerController.getInstance();
        meter = MeterServiceController.getInstance();
        if (setting == null || meter == null) {
            throw new IllegalStateException("原厂仪表或设置服务尚未就绪");
        }
        navi = new MeterNaviInfo();
        track = new MeterAudioIQTInfo();
    }

    /**
     * 开始收仪表服务来要东西的通知。回调在调用这个方法的线程上。
     * - 导航：原厂的 ThirdPartyService 收到它会把车机自带导航的状态写给仪表，自带导航没在用时写的是「不在导航」，会盖掉我们的箭头。
     * - 曲目：原厂的 av 会应答，爱趣听没准备好时写的是空歌名，会盖掉我们的曲目。
     * - 音源：原厂的 av 会回音源编号（setSourceType），那个不归我们管，我们只借这个时机把曲目再发一遍。
     */
    void openMeterAsks(final Events events) {
        meterListener = new MeterServiceListener() {
            @Override
            public void OnNotifySetNaviInfo() {
                events.meterAsks();
            }

            @Override
            public void OnNotifySetAudioData() {
                events.meterAsksTrack(false);
            }

            @Override
            public void OnNotifySetAudioSource() {
                events.meterAsksTrack(true);
            }

            @Override
            public void OnNotifyChangeAudioSource(int source) {
                if (source == MEDIA_SOURCE) events.flowPicked();
            }
        };
        meterRef = new WeakReference<>(meterListener);
        meter.registerMeterServiceListener(meterRef);
    }

    /** 车机当前选的地图是不是高德。仪表只收和它一致的那套编号。读不到按高德。 */
    boolean amap() {
        return setting.getMapType() != 0;
    }

    /** 原厂声音设置里的「导航混音」：1 是音乐衰减输出，0 是直混。车机自己记着，原厂的播报也归它管。 */
    int duck() {
        return setting.getMixATT();
    }

    /** 改「导航混音」。返回车机收没收：改好要过约 20 毫秒，马上 [duck] 读到的还是旧的。 */
    boolean duck(boolean on) {
        return setting.setMixATT(on ? 1 : 0) == 1;
    }

    /** 显示一个转向。[code] 是 [Turns#code] 给的图标编号。各栏的填法是实车上显示对了的那一组。[dir] 见 [clear]，不知道时填 0。 */
    boolean turn(boolean amap, int code, int distance, String road, float dir) {
        navi.setNaviInfoType(amap ? 1 : 2);
        navi.setNaviState(1);                 // 在导航
        navi.setArriveEventType(-1);
        navi.setMapDrawingMode(2);            // 车头朝上
        navi.setGuideState(2);                // 逐个路口提示
        navi.setVehicleDir(Math.max(dir, 0f));
        navi.setGuideDir(code);
        navi.setRoundAboutNum(0);             // 环岛靠图标编号认，这一栏不填
        navi.setNextRdName(road);
        navi.setNextRdDistance(distance);     // 米
        return meter.setNaviInfo(navi);
    }

    /**
     * 收回转向提示。[dir] 是车头方向（正北 0，顺时针，不到 360），仪表的指南针用它；不知道是负数。
     * 仪表在「不在导航」时也认方向，但地图画法要是有效的（填 0 指南针就没了）。
     */
    boolean clear(boolean amap, float dir) {
        navi.setNaviInfoType(amap ? 1 : 2);
        navi.setNaviState(2);                 // 不在导航
        navi.setArriveEventType(-1);
        navi.setMapDrawingMode(dir < 0 ? 0 : 2);
        navi.setGuideState(0);
        navi.setVehicleDir(Math.max(dir, 0f));
        navi.setGuideDir(0);
        navi.setRoundAboutNum(0);
        navi.setNextRdName("");
        navi.setNextRdDistance(0);
        return meter.setNaviInfo(navi);
    }

    /**
     * 曲目写到仪表里爱趣听的那一条，只有文字。三个都给空串是清掉。
     * 不切车机的音源：仪表显示哪一条跟着车机当前的音源走。
     */
    boolean track(String title, String artist, String album) {
        track.setTrackName(title);
        track.setArtistName(artist);
        track.setAlbumName(album);
        return meter.setAudioIQTInfo(track);
    }

    /**
     * 把仪表「选择音源」里的列表再发一遍。仪表服务只在收到列表时取一次名字，所以改了名字要补发，它发现文字变了才会发给仪表。
     * 内容和先后照原厂 av 开机时发的那一份：能用的是 true。爱趣听和 AUX 排在一起，AUX 要先放。
     */
    boolean sources(boolean aux) {
        int[] all = media.getSourceList(FRONT);
        if (all == null || all.length == 0) return false;      // 还没准备好，发出去仪表上就一个都不剩了
        HashMap<Integer, Boolean> map = new HashMap<>();
        for (int id : new int[]{202, 203, 201, 205}) map.put(id, usable(all, id));
        if (aux) map.put(204, usable(all, 204));
        if (usable(all, MEDIA_SOURCE)) map.put(MEDIA_SOURCE, true);
        return meter.setSourceMap(map);
    }

    private boolean usable(int[] all, int id) {
        for (int have : all) if (have == id) return media.getSourceStatus(id) == USABLE;
        return false;
    }

    // ---------------------------------------------------------------- 昼夜

    /** 开始跟车灯。返回现在是不是黑夜；读不到时抛错。回调在调用这个方法的线程上。 */
    boolean openNight(final Events events) {
        misc = MiscController.getInstance();
        if (misc == null) throw new IllegalStateException("昼夜服务未就绪");
        boolean now = night();
        miscListener = new MiscManagerListener() {
            @Override
            public void onDayNightChanged(int status) {
                // 不用回调带的值：它和读取接口的白天黑夜是不是同一个方向没有确认过，重新读一次最稳
                try {
                    events.night(night());
                } catch (Throwable e) {
                    // 这一次没读到或服务异常：保持原样，不能弄崩车机线程
                }
            }
        };
        miscRef = new WeakReference<>(miscListener);
        misc.registerMiscManagerListener(miscRef);
        return now;
    }

    @SuppressWarnings("deprecation")
    @SuppressLint("UseValueOf")
    private boolean night() {
        Integer out = new Integer(-1);        // 必须是新建的对象，见类注释
        if (misc.getDayNightSts(out) != 0 || out < 0) throw new IllegalStateException("读不到昼夜状态");
        return out == 1;
    }

    // ---------------------------------------------------------------- 车速

    /** 开始收车速脉冲。回调在 [looper] 的线程上，每个脉冲周期一次。 */
    void openSpeed(final Events events, Looper looper) {
        GpsChipsController gps = GpsChipsController.getInstance();
        if (gps == null) throw new IllegalStateException("车速服务未就绪");
        speedListener = new GpsChipsListener(looper) {
            @Override
            public void OnSpeedChanged(GpsChipsController.GC_Speed s) {
                if (s == null || !Float.isFinite(s.speed)) return;
                // 米每秒，倒车是负的
                try {
                    events.speed((int) (Math.abs(s.speed) * 3.6f + 0.5f));
                } catch (Throwable ignored) {
                }
            }
        };
        speedRef = new WeakReference<>(speedListener);
        gps.registerListener(speedRef);
    }

    /** 开始收陀螺仪，不用了要 [closeGyro]。回调在 [looper] 的线程上。 */
    void openGyro(final Events events, Looper looper) {
        GpsChipsController gps = GpsChipsController.getInstance();
        if (gps == null) throw new IllegalStateException("陀螺仪服务未就绪");
        closeGyro();
        gyroListener = new GpsChipsListener(looper) {
            @Override
            public void OnGyroscopeInfoChanged(GpsChipsController.GC_Gyro g) {
                if (g == null || !Float.isFinite(g.valueZ)) return;
                try {
                    events.gyro(-g.valueZ, g.interval);       // 竖直轴，往左转是正的
                } catch (Throwable ignored) {
                }
            }
        };
        gyroRef = new WeakReference<>(gyroListener);
        gps.registerListener(gyroRef);
    }

    void closeGyro() {
        if (gyroRef == null) return;
        try {
            GpsChipsController gps = GpsChipsController.getInstance();
            if (gps != null) gps.removeListener(gyroRef);
        } catch (Throwable ignored) {
        }
        gyroRef = null;
        gyroListener = null;
    }

    // ---------------------------------------------------------------- 方向盘语音键、电话键、MODE 键

    private static final int KEY_VOICE = 570;     // 先锋加的 KEYCODE_EXTEND_WIRED_VR
    private static final int KEY_PHONE = 561;     // KEYCODE_EXTEND_WIRED_PHONE
    private static final int KEY_MODE = 567;      // KEYCODE_EXTEND_WIRED_MODE
    /** 车机按这个数从小到大问每一家要不要这个键。系统界面登记在 0、10、11，语音键它在 11 才处理，我们排在它前面。 */
    private static final int BEFORE_SYSTEM = 5;

    /** 开始收语音键、电话键、MODE 键。只是登记在系统的内存里，我们的进程一没，系统自己就去掉。 */
    void openKeys(Context context, final Events events) {
        keyListener = new KeyManagerListener() {
            // 按下是我们接的，松开和重复也归我们
            private boolean voice;
            private boolean phone;
            private boolean mode;

            @Override
            public synchronized boolean onKeyEvent(KeyEvent e) {
                if (e == null) return false;
                try {
                    int code = e.getKeyCode();
                    boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
                    boolean first = down && e.getRepeatCount() == 0;
                    if (code == KEY_VOICE) {
                        if (first) voice = events.voice(true);
                        boolean ours = voice;
                        if (!down && ours) {
                            voice = false;
                            events.voice(false);
                        }
                        return ours;
                    }
                    if (code == KEY_PHONE) {
                        if (first) phone = events.phone(true);
                        boolean ours = phone;
                        if (!down && ours) {
                            phone = false;
                            events.phone(false);
                        }
                        return ours;
                    }
                    if (code == KEY_MODE) {
                        if (first) mode = events.mode();
                        boolean ours = mode;
                        if (!down) mode = false;
                        if (ours) return true;
                    }
                    if (first) events.otherKey(code);
                    return false;
                } catch (Throwable ignored) {
                    return false;
                }
            }
        };
        keyRef = new WeakReference<>(keyListener);
        KeyManagerController km = KeyManagerController.getInstance(context);
        if (km == null) throw new IllegalStateException("按键服务未就绪");
        km.registerKeyManagerListener(keyRef, BEFORE_SYSTEM);
    }

    // ---------------------------------------------------------------- 音源、麦克风

    private static final int TURNING_ON = 1;     // 这个音源要上了。随后是 2（换好了），旧的那个是 0
    private static final int BY_MODE_KEY = 3;    // 原因：按了 MODE 键

    /** 开始收音源变化。回调在调用这个方法的线程上。 */
    void openSource(final Events events) {
        MediaController m = MediaController.getInstance();
        if (m == null) throw new IllegalStateException("音源服务未就绪");
        mediaListener = new MediaListener() {
            // 车机上两个都有，没确认它叫的是哪一个。收到只是去重新读一次，叫两遍也没关系
            @Override
            public void onCurSourceChanged(int display, int source, int state) {
                events.source();
            }

            @Override
            public void onCurSourceChanged(int display, int source, int state, int reason) {
                events.source();
                if (display == FRONT && source == MEDIA_SOURCE && state == TURNING_ON && reason == BY_MODE_KEY) events.flowPicked();
            }
        };
        mediaRef = new WeakReference<>(mediaListener);
        m.registerListener(mediaRef);
        media = m;
    }

    boolean hasSource() {
        return media != null;
    }

    int source() {
        return media.getCurSource(FRONT);
    }

    /** 切到爱趣听的音源。车机稍后才换好，换好了会通知。 */
    void selectMedia() {
        media.change2Source(FRONT, MEDIA_SOURCE);
    }

    /** 车机的麦克风一次只归一个应用，不归我们时录到的是静音。返回是不是已经归我们。 */
    boolean takeMic(String me) {
        return me.equals(media.getCurMicToken()) || (media.requestMicOn(me) && me.equals(media.getCurMicToken()));
    }

    void giveMic(String me) {
        if (me.equals(media.getCurMicToken())) media.requestMicOff(me);
    }
    private static final String WIFI_MODE = "7##2#1#FAL#P#T003#0000000039";   // DATA_MGR_DATA_KEY_WIFI_STATUS，一个字节

    /** 车机记着的联网方式，见 [WifiMode]。读不出回 -1。 */
    static int wifiMode() {
        DataManager dm = DataManager.getInstance();
        if (dm == null) return -1;
        byte[] data = new byte[4];
        Integer size = new Integer(4);        // 必须是新建的对象，见类注释
        return dm.GetDataInfo(WIFI_MODE, data, size) == 0 ? data[0] : -1;
    }

    static boolean wifiMode(int mode) {
        DataManager dm = DataManager.getInstance();
        return dm != null && dm.SetDataInfo(WIFI_MODE, new byte[]{(byte) mode}, 1) == 0;
    }
}
