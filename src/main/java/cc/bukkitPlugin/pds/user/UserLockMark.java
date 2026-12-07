package cc.bukkitPlugin.pds.user;

import java.io.File;
import java.io.IOException;
import java.sql.SQLException;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;

import org.bukkit.Bukkit;

import cc.bukkitPlugin.commons.Log;
import cc.bukkitPlugin.pds.PlayerDataSQL;
import cc.bukkitPlugin.pds.storage.IStorage;
import cc.bukkitPlugin.pds.util.CPlayer;
import cc.commons.util.FileUtil;

public class UserLockMark {

    public static File LogFile = null;

    /** 已加锁玩家；写库在主线程之外进行，因此用并发集合 */
    private static final Set<String> Locks =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    public UserLockMark(PlayerDataSQL pPlugin) {

    }

    public static boolean addLockedUser(CPlayer pPlayer) {
        return Locks.add(pPlayer.getUUIDOrName().toLowerCase());
    }

    public static boolean removeLockedUser(CPlayer pPlayer) {
        return Locks.remove(pPlayer.getUUIDOrName().toLowerCase());
    }

    public static boolean isSameLockState(CPlayer pPlayer, boolean pLock) {
        return Locks.contains(pPlayer.getUUIDOrName().toLowerCase()) == pLock;
    }

    public static boolean autoLockState(CPlayer pPlayer, boolean pLock) {
        String tId = pPlayer.getUUIDOrName().toLowerCase();
        if (pLock) return Locks.add(tId);
        else return Locks.remove(tId);
    }

    public static void clear() {
        Locks.clear();
    }

    public static void unlockLoggedUser(PlayerDataSQL pPlugin) {
        String tServerDir = pPlugin.getDataFolder().getAbsoluteFile().getParentFile().getParentFile().getName();
        LogFile = new File(pPlugin.getDataFolder().getAbsolutePath(), "LockUser_" + tServerDir + ".txt");
        String tContent = "";
        try {
            tContent = FileUtil.readContent(LogFile, "UTF-8");
        } catch (RuntimeException e) {
            Log.severe(null, "读取锁定玩家缓存时出错", e);
        }

        IStorage tStorage = pPlugin.getStorage();
        int tAmount_L = 0, tAmount_uL = 0;
        for (String sName : tContent.split("\r?\n")) {
            if ((sName = sName.trim().toLowerCase()).isEmpty()) continue;
            tAmount_L++;
            CPlayer pPlayer = CPlayer.fromNameOrUUID(sName);
            if (pPlayer.isOnline()) continue;

            try {
                tAmount_uL += tStorage.update(pPlayer, new String[]{User.COL_LOCK}, new Object[]{false}) ? 1 : 0;
            } catch (SQLException e) {
                Log.severe(null, "解锁锁定玩家 " + sName + " 缓存时出错", e);
                Locks.add(sName);
            }
        }
        // 名单里的行可能早已解锁或已被删除,update 返回 false 只代表"这一行没有被改动",
        // 不能据此断言仍然锁定,因此只陈述事实
        if (tAmount_L != 0 && tAmount_L > tAmount_uL) {
            Log.warn("读取了 " + tAmount_L + " 个数据锁定的玩家,实际解锁了 " + tAmount_uL + " 个,"
                    + "其余 " + (tAmount_L - tAmount_uL) + " 个的锁定状态未变更;"
                    + "如仍有玩家无法进入服务器,可用 pds unlock <UUID> 或 pds unlock * 手动解除");
        } else if (tAmount_uL != 0) {
            Log.info("读取了 " + tAmount_L + " 个数据锁定的玩家,实际解锁了 " + tAmount_uL + " 个");
        }
    }

    public static boolean save() {
        if(Bukkit.isPrimaryThread()) return save0();
        try {
            return Bukkit.getScheduler().callSyncMethod(PlayerDataSQL.getInstance(), () -> save0()).get();
        } catch (InterruptedException | ExecutionException e) {
            Log.severe("error on invoke save task", e);
            return false;
        }
    }

    protected static boolean save0() {
        try {
            FileUtil.createNewFile(LogFile, true);

            StringBuilder tSBuilder = new StringBuilder();
            for (String sName : Locks) {
                tSBuilder.append(sName).append("\n");
            }

            // 集合为空时也要写空文件：否则文件会一直保留上一次的非空快照，
            // 下次启动会照着陈旧名单去解锁，掩盖真实状态
            FileUtil.writeData(LogFile, tSBuilder.toString().getBytes("UTF-8"));
            return true;
        } catch (IOException e) {
            Log.severe(null, "保存锁定玩家缓存时出错", e);
        }
        return false;
    }
}
