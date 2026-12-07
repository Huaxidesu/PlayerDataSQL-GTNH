package cc.bukkitPlugin.pds.manager;

import org.bukkit.command.CommandSender;

import cc.bukkitPlugin.commons.Log;
import cc.bukkitPlugin.commons.plugin.manager.fileManager.TConfigManager;
import cc.bukkitPlugin.pds.PlayerDataSQL;

public class ConfigManager extends TConfigManager<PlayerDataSQL> {

    public int mSyncDelay = 40;
    public boolean mKickOnReadSQLError = true;
    public boolean mNoRestoreIfSQLDataNotExist = true;
    public boolean mUUIDMode = false;
    public boolean mForceUseLockData = false;
    /** 等待数据锁解除的重试次数，每次间隔 SyncDelay tick */
    public int mLockRetryCount = 12;
    /** 重试用尽仍锁定且等待期间数据未变化时，清除陈旧锁并重新载入 */
    public boolean mClearStaleLock = true;

    public ConfigManager(PlayerDataSQL pPlugin) {
        super(pPlugin, "1.0");
    }

    @Override
    public void addDefaults() {
        super.addDefaults();
        this.mConfig.addDefault("Plugin.UseUUID", false, "使用UUID保存数据(如果无需求不要开启)");
        this.mConfig.addDefault("Plugin.SyncDelay", this.mSyncDelay, "背包还原延迟(tick),重要");
        this.mConfig.addDefault("Plugin.KickOnReadSQLError", this.mKickOnReadSQLError, "读取SQL错误时踢出玩家");
        this.mConfig.addDefault("Plugin.NoRestoreIfSQLDataNotExist", this.mNoRestoreIfSQLDataNotExist,
                "如果数据库玩家数据不存在(在等待足够长时间后),PDS将不会从数据库还原玩家数据",
                "此项配置的目的为可以自动导入数据未在数据库中的玩家,如果未开启,PDS将使用空白数据还原玩家",
                "如果想使用此功能导入玩家数据,注意,数据库内一定要不存在该玩家的数据文件,并且玩家首次登录并且使用了此插件的服务器一定要有玩家的正确存档");
        this.mConfig.addDefault("Plugin.ForceUseLockData", this.mForceUseLockData, "在指定超时时间读取数据仍然锁定,使用锁定的数据还原玩家"
                + "否则会将会以读取SQL错误为由踢出玩家");
        this.mConfig.addDefault("Plugin.LockRetryCount", this.mLockRetryCount,
                "等待玩家数据锁解除的重试次数,每次间隔 SyncDelay tick",
                "超过此次数仍锁定,按 ClearStaleLock 的设定处理;128tick 间隔下 12 次约等于 12 秒");
        this.mConfig.addDefault("Plugin.ClearStaleLock", this.mClearStaleLock,
                "重试用尽且等待期间数据没有任何变化时,判定为陈旧数据锁并清除后重新载入",
                "清除只写 locked 列,不改动玩家数据;若等待期间数据被其他子服改写则不会清除",
                "设为 false 则恢复旧行为: 直接以读取SQL错误为由踢出玩家");

    }

    @Override
    public boolean reloadConfig(CommandSender pSender) {
        if (!super.reloadConfig(pSender)) {
            Log.severe(pSender, C("MsgErrorHappendWhenReloadConfig"));
            return false;
        }
        this.checkUpdate();
        this.addDefaults();

        this.mSyncDelay = this.mConfig.getInt("Plugin.SyncDelay", this.mSyncDelay);
        this.mKickOnReadSQLError = this.mConfig.getBoolean("Plugin.KickOnReadSQLError", this.mKickOnReadSQLError);
        this.mNoRestoreIfSQLDataNotExist = this.mConfig.getBoolean("Plugin.NoRestoreIfSQLDataNotExist", this.mNoRestoreIfSQLDataNotExist);
        this.mUUIDMode = this.mConfig.getBoolean("Plugin.UseUUID", this.mUUIDMode);
        this.mForceUseLockData = this.mConfig.getBoolean("Plugin.ForceUseLockData", this.mForceUseLockData);
        this.mLockRetryCount = this.mConfig.getInt("Plugin.LockRetryCount", this.mLockRetryCount);
        this.mClearStaleLock = this.mConfig.getBoolean("Plugin.ClearStaleLock", this.mClearStaleLock);

        this.reloadModles(pSender);
        Log.info(pSender, C("MsgConfigReloaded"));
        return this.saveConfig(null);
    }
}
