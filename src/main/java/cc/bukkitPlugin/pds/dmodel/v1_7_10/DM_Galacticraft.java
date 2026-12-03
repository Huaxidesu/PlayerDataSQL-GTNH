package cc.bukkitPlugin.pds.dmodel.v1_7_10;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;

import cc.bukkitPlugin.pds.PlayerDataSQL;
import cc.bukkitPlugin.pds.util.CPlayer;
import cc.commons.util.reflect.FieldUtil;
import cc.commons.util.reflect.MethodUtil;

/**
 * 星系装备(Galacticraft)。
 * <p>
 * 宇航服相关物品不占玩家背包，而是存在 Forge 扩展属性 {@code GCPlayerStats} 的
 * {@code InventoryExtended} 中，共 10 个槽位：
 * </p>
 * <pre>
 * 0 氧气面罩 maskInSlot        5 频率模块 frequencyModuleInSlot
 * 1 宇航服   gearInSlot        6 热能头盔 thermalHelmetInSlot
 * 2 氧气罐1  tankInSlot1       7 热能胸甲 thermalChestplateInSlot
 * 3 氧气罐2  tankInSlot2       8 热能护腿 thermalLeggingsInSlot
 * 4 降落伞   parachuteInSlot   9 热能靴子 thermalBootsInSlot
 * </pre>
 * <p>
 * 除装备外，同一份属性还保存已解锁图纸 {@code Schematics}、火箭货舱 {@code RocketItems}、
 * 发射台物品 {@code LaunchpadStack}、燃料与太空矿机计数。这些都是玩家资产，
 * 切服后丢失会造成实际损失，因此随装备一并同步。
 * </p>
 * <p>
 * 序列化直接复用模组自身的 {@code saveNBTData}/{@code loadNBTData}，不自行拼装 NBT：
 * 手工构造的物品 NBT 在 Crucible 上无法反序列化（物品注册表字段名与 MCP 名不一致），
 * 走模组自己的读写路径可以完全绕开该问题。
 * </p>
 */
public class DM_Galacticraft extends ADM_InVanilla {

    private static final String PROPERTY_CLASS = "micdoodle8.mods.galacticraft.core.entities.player.GCPlayerStats";
    private static final String PROPERTY_NAME = "GCPlayerStats";
    private static final String HANDLER_CLASS = "micdoodle8.mods.galacticraft.core.entities.player.GCPlayerHandler";

    /** 装备槽位数 */
    private static final int SLOT_COUNT = 10;

    /** GCPlayerStats.extendedInventory 字段 */
    private Field field_GCPlayerStats_extendedInventory;
    /** InventoryExtended.inventoryStacks 字段 */
    private Field field_InventoryExtended_inventoryStacks;

    /** void checkGear(EntityPlayerMP, GCPlayerStats, boolean) */
    private Method method_GCPlayerHandler_checkGear;

    public DM_Galacticraft(PlayerDataSQL pPlugin) {
        super(pPlugin, PROPERTY_CLASS, PROPERTY_NAME);
    }

    @Override
    public String getModelId() {
        return "Galacticraft";
    }

    @Override
    public String getDesc() {
        return "星系装备与载具数据";
    }

    @Override
    protected boolean initOnce() throws Exception {
        Class.forName("micdoodle8.mods.galacticraft.core.GalacticraftCore");
        this.initExProp();

        this.field_GCPlayerStats_extendedInventory = FieldUtil.getField(this.mExPropClazz, "extendedInventory", true);
        Class<?> tInvClazz = this.field_GCPlayerStats_extendedInventory.getType();
        this.field_InventoryExtended_inventoryStacks = FieldUtil.getField(tInvClazz, "inventoryStacks", true);

        try {
            Class<?> tHandlerClazz = Class.forName(HANDLER_CLASS);
            this.method_GCPlayerHandler_checkGear = MethodUtil.getMethod(tHandlerClazz, "checkGear",
                    new Class<?>[] { Class.forName("net.minecraft.entity.player.EntityPlayerMP"), this.mExPropClazz,
                            boolean.class },
                    true);
        } catch (Throwable ignore) {
            // 外观同步属增强项,取不到时数据读写仍可用
        }

        return true;
    }

    /**
     * 未穿戴任何星系装备时不写库
     * <p>
     * 该属性对象对每个玩家都存在，直接保存会给所有人留下一条无意义记录。
     * </p>
     */
    @Override
    public byte[] getData(CPlayer pPlayer, Map<String, byte[]> pLoadedData) throws Exception {
        Object tExProp = this.getExProp(pPlayer);
        if (tExProp == null) return new byte[0];
        if (this.isInventoryEmpty(tExProp)) return new byte[0];

        return super.getData(pPlayer, pLoadedData);
    }

    /** 判定 10 个装备槽是否全空 */
    private boolean isInventoryEmpty(Object pExProp) {
        try {
            Object tInv = FieldUtil.getFieldValue(this.field_GCPlayerStats_extendedInventory, pExProp);
            if (tInv == null) return true;
            Object[] tStacks = (Object[]) FieldUtil.getFieldValue(this.field_InventoryExtended_inventoryStacks, tInv);
            if (tStacks == null) return true;
            for (int i = 0; i < Math.min(SLOT_COUNT, tStacks.length); i++) {
                if (tStacks[i] != null) return false;
            }
        } catch (Throwable ignore) {
            return false;
        }
        return true;
    }

    @Override
    protected void updateToAround(CPlayer pPlayer, Object pExProp) {
        this.syncGearToClient(pPlayer, pExProp);
    }

    /**
     * 强制向客户端重发装备外观
     * <p>
     * 插件直接改写 {@code extendedInventory}，绕过了模组在玩家穿戴时发送
     * {@code C_UPDATE_GEAR_SLOT} 的流程；虽然模组每 tick 会调用 {@code checkGear} 比对缓存，
     * 但缓存字段与新值恰好相同时不会发包，画面仍可能是旧的。
     * 这里以 {@code forceSend = true} 调用模组自身的 {@code checkGear}，
     * 由模组按其内部规则逐槽位补发，避免自行拼装枚举与判定条件。
     * </p>
     */
    private void syncGearToClient(CPlayer pPlayer, Object pExProp) {
        if (this.method_GCPlayerHandler_checkGear == null) return;
        if (pExProp == null) return;

        Object tNMSPlayer = pPlayer.getNMSPlayer();
        if (tNMSPlayer == null) return;

        try {
            MethodUtil.invokeStaticMethod(this.method_GCPlayerHandler_checkGear,
                    new Object[] { tNMSPlayer, pExProp, Boolean.TRUE });
        } catch (Throwable ignore) {
            // 外观同步失败不影响数据一致性
        }
    }

}