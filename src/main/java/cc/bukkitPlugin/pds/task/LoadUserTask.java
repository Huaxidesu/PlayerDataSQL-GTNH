package cc.bukkitPlugin.pds.task;

import cc.bukkitPlugin.pds.events.PlayerDataLoadCompleteEvent;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import cc.bukkitPlugin.commons.Log;
import cc.bukkitPlugin.pds.PlayerDataSQL;
import cc.bukkitPlugin.pds.user.User;
import cc.bukkitPlugin.pds.user.UserLockMark;
import cc.bukkitPlugin.pds.user.UserManager;
import cc.bukkitPlugin.pds.util.CPlayer;
import cc.commons.util.ToolKit;

/**
 * Created on 16-1-2.
 */
public class LoadUserTask implements Runnable {

    /** 等待锁定解除的默认重试次数，每次间隔 {@code SyncDelay} tick */
    private static final int DEFAULT_RETRY_COUNT = 12;
    /** 绝对等待上限，防止「数据一直在被改写」时线程无法退出 */
    private static final long MAX_WAIT_MS = 120000L;

    private final CPlayer mPlayer;
    private final String mName;
    private UserManager mUserMan;

    protected int mRetry;
    protected PlayerDataSQL mPlugin;
    protected boolean mDone = false;
    /** 毫秒 */
    private int mInterval;
    /** 上一轮读到的原始数据，用于判断等待期间是否有其他子服在写 */
    private byte[] mLastLockedBlob;
    /** 本轮是否已经清除过一次陈旧锁，保证只清一次 */
    private boolean mStaleLockCleared;
    /** 绝对等待截止时间，毫秒时间戳 */
    private final long mDeadline = System.currentTimeMillis() + MAX_WAIT_MS;

    public LoadUserTask(Player pForPlayer, UserManager pUserMan) {
        this(new CPlayer(pForPlayer), pUserMan);
    }

    public LoadUserTask(String pForPlayer, UserManager pUserMan) {
        this(new CPlayer(pForPlayer), pUserMan);
    }

    public LoadUserTask(CPlayer pForPlayer, UserManager pUserMan) {
        this.mPlayer = pForPlayer;
        this.mName = pForPlayer.getName();

        this.mUserMan = pUserMan;
        this.mPlugin = pUserMan.getPlugin();
        this.mInterval = ToolKit.between(1, 200, this.mPlugin.getConfigManager().mSyncDelay) * 50;
    }

    @Override
    public void run() {
        if (!this.mPlayer.isValid()) return;

        while (this.mUserMan.isLocked(this.mPlayer.getPlayer())) {
            try {
                Thread.sleep(this.mInterval);
            } catch (InterruptedException exp) {
                Log.severe(this.mPlugin.C("MsgErrorOnLoadingDataWait"), exp);
            }
            if (this.mDone || !this.mPlugin.isEnabled()) return;

            // 绝对上限：数据持续被改写时重试预算会不断重置，必须有硬截止时间
            if (System.currentTimeMillis() > this.mDeadline) {
                this.kickOnLockTimeout();
                return;
            }

            ++this.mRetry;

            User tUser = null;
            try {
                tUser = this.mUserMan.loadUser(this.mPlayer);
            } catch (Throwable exp) {
                Log.severe("载入玩家 " + this.mName + " 的数据时发生错误", exp);
                if (this.tryKickIfError()) return;
                continue;
            }

            try {
                if (tUser != null && tUser.isLocked()) {
                    // 等待期间数据被改写说明另一台子服正在收尾，重置预算继续等
                    if (this.dataChangedWhileLocked(tUser)) continue;
                    if (this.mRetry <= this.retryLimit()) {
                        Log.debug("Load user data " + this.mName + " fail " + mRetry + "(Locked)");
                        continue;
                    }
                    if (this.mPlugin.getConfigManager().mForceUseLockData) {
                        Log.warn("Use locked data to restore user " + this.mName);
                    } else if (this.clearStaleLock(tUser)) {
                        continue;
                    } else {
                        this.kickOnLockTimeout();
                        return;
                    }
                } else if (tUser == null && this.mRetry <= this.retryLimit()) {
                    Log.debug("Load user data " + this.mName + " fail " + mRetry + "(no data and wait)");
                    continue;
                }

                this.restoreUser(tUser, false);
                Bukkit.getScheduler().callSyncMethod(this.mPlugin, Executors.callable(() -> Bukkit.getPluginManager().callEvent(new PlayerDataLoadCompleteEvent(this.mPlayer.getPlayer()))));
                break;
            } catch (Throwable exp) {
                Log.severe(exp);
            }
        }

        if (!this.mDone && !this.mUserMan.isLocked(this.mPlayer.getPlayer())) { // maybe player quit the game
            Log.debug("Cancel load data task for " + this.mName + ", player may already quit game");
        }

    }

    /** 等待锁定解除的重试次数，取配置值并保证至少 1 次 */
    private int retryLimit() {
        int tLimit = this.mPlugin.getConfigManager().mLockRetryCount;
        return tLimit > 0 ? tLimit : DEFAULT_RETRY_COUNT;
    }

    /**
     * 比对等待期间的数据快照。
     *
     * <p>若与上一轮不同，说明另一台子服仍在对该行写入，此时既不能清锁也不能判为陈旧，
     * 只能把重试预算重置后继续等待（绝对上限由 {@link #mDeadline} 兜住）。</p>
     *
     * @return 数据确实变化、本轮应直接进入下一轮等待时返回 true
     */
    private boolean dataChangedWhileLocked(User pUser) {
        byte[] tNow = pUser.getData();
        if (this.mLastLockedBlob == null) {
            this.mLastLockedBlob = tNow;
            return false;
        }
        if (!Arrays.equals(this.mLastLockedBlob, tNow)) {
            this.mLastLockedBlob = tNow;
            this.mRetry = 0;
            Log.warn("玩家 " + this.mName + " 的数据在等待期间被其他服务器改写，继续等待");
            return true;
        }
        return false;
    }

    /**
     * 清除陈旧的数据锁并重新载入。
     *
     * <p>判定条件：等待满 {@link #retryLimit()} 轮、期间数据字节未发生变化、
     * 且本次登录尚未清过锁。满足时只把 {@code locked} 列置为 false，
     * 绝不改动数据列 —— 数据内容仍由上一台子服最后写入的版本决定，
     * 因此这里会打 WARN 提示可能读到较旧的数据。</p>
     *
     * @return 已清除并应重新载入时返回 true
     */
    private boolean clearStaleLock(User pUser) {
        if (this.mStaleLockCleared || !this.mPlugin.getConfigManager().mClearStaleLock) return false;

        try {
            boolean tCleared = this.mPlugin.getStorage()
                    .update(this.mPlayer, new String[]{User.COL_LOCK}, new Object[]{false});
            if (!tCleared) return false;

            this.mStaleLockCleared = true;
            this.mRetry = 0;
            this.mLastLockedBlob = null;
            UserLockMark.removeLockedUser(this.mPlayer);
            Log.warn("玩家 " + this.mName + " 的数据锁超时，已清除陈旧锁并重新载入（数据可能为上一台子服的最后一次保存）");
            // 玩家在等待期间没有任何数据，需要明确告知结果，否则只会觉得进服卡了一段
            final Player tOnline = this.mPlayer.getPlayer();
            if (tOnline != null) {
                Bukkit.getScheduler().runTask(this.mPlugin,
                        () -> tOnline.sendMessage(this.mPlugin.C("MsgStaleLockCleared").replace("%player%", this.mName)));
            }
            return true;
        } catch (SQLException exp) {
            Log.severe("清除玩家 " + this.mName + " 的陈旧数据锁时发生错误", exp);
            return false;
        }
    }

    /** 锁定超时且无法自愈时按配置踢出玩家 */
    private void kickOnLockTimeout() {
        if (this.tryKickIfError()) {
            // 保持与 1.3.1 及更早版本完全一致的文案：运维通告与日志检索依赖这一行
            Log.info("用户数据锁定,踢出玩家");
        } else {
            Log.warn("玩家 " + this.mName + " 的数据被锁定,且未开启踢出配置,本次跳过数据还原");
            this.mUserMan.unlockUser(this.mPlayer.getPlayer(), false);
        }
    }

    /**
     * 根据配置,如果数据读取错误,踢出玩家
     * 
     * @return 是否踢出玩家
     */
    protected boolean tryKickIfError() {
        if (this.mPlugin.getConfigManager().mKickOnReadSQLError) {
            PlayerDataSQL.kickPlayerOnError(this.mPlayer);
            this.mDone = true;
            return true;
        }
        return false;
    }

    protected void restoreUser(User pUser, boolean pException) {
        this.mDone = true;

        boolean tNoRestore = this.mPlugin.getConfigManager().mNoRestoreIfSQLDataNotExist;
        if (pUser == null && (pException || !tNoRestore)) {
            Log.debug("Use blank data restore for player " + this.mName);
            pUser = new User(this.mPlayer);
        }
        Consumer<Boolean> tCall = pSuccess -> {
            if (pSuccess && this.mUserMan.isLocked(this.mPlayer.getPlayer())) {
                this.mUserMan.createSaveTask(this.mPlayer);
                Bukkit.getScheduler().runTaskLater(this.mPlugin, ()->UserLockMark.save(), 2);
            }

            this.mUserMan.unlockUser(this.mPlayer.getPlayer(), false);
        };
        if (pUser != null) {
            this.mUserMan.restoreUser(this.mPlayer, pUser, tCall);
        } else {
            Log.debug("duce setting NoRestoreIfSQLDataNotExist=true,plugin skip load user data");
            tCall.accept(false);
        }

    }

}
