package cc.bukkitPlugin.pds.task;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import cc.bukkitPlugin.commons.Log;
import cc.bukkitPlugin.pds.user.User;
import cc.bukkitPlugin.pds.user.UserManager;
import cc.bukkitPlugin.pds.util.CPlayer;

/**
 * Created on 16-1-4.
 */
public class DailySaveTask implements Runnable {

    public final CPlayer mPlayer;
    private UserManager pPlayer;

    private int mTaskId;
    private int mSaveCount;
    private UserManager mUserMan;

    public DailySaveTask(CPlayer pPlayer, UserManager pUserMan) {
        this.mPlayer = pPlayer;
        this.mUserMan = pUserMan;
    }

    @Override
    public synchronized void run() {
        User tUser = this.mUserMan.getUserData(this.mPlayer, false);
        if (tUser == null) {
            Log.debug("Cancel task for " + this.mPlayer.getName() + " offline!");
            Bukkit.getScheduler().cancelTask(mTaskId);
        } else {
            this.mSaveCount++;
            Log.debug("Save user " + this.mPlayer.getName() + " count " + this.mSaveCount + '.');
            Bukkit.getScheduler().runTaskAsynchronously(this.mUserMan.getPlugin(), () -> {
                // 序列化在主线程完成，异步只负责写库；此处必须复核在线状态 ——
                // 玩家若在派发后立刻退服，这次写入会把 locked=true 覆盖到已经解锁的行走，
                // 留下一把无人持有的锁，导致该玩家下次进服被判定为数据锁定并踢出。
                Player tPlayer = this.mPlayer.getPlayer();
                if (tPlayer == null || !tPlayer.isOnline()) {
                    Log.debug("Skip periodic save for " + this.mPlayer.getName() + ", already offline");
                    return;
                }
                this.mUserMan.saveUser(tUser, true);
            });
        }
    }

    public void setTaskId(int taskId) {
        this.mTaskId = taskId;
    }

}
