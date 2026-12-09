package cc.bukkitPlugin.pds.util;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import org.bukkit.entity.Player;

import cc.bukkitPlugin.commons.Log;
import cc.bukkitPlugin.commons.nmsutil.NMSUtil;
import cc.bukkitPlugin.commons.nmsutil.nbt.NBTUtil;

/**
 * 整份玩家数据还原之后的收尾同步。
 *
 * <p>还原走的是 {@code EntityPlayer.readEntityFromNBT}，它只覆盖玩家字段，
 * 不处理 Forge 的 {@code ForgeData} 与其上的扩展属性：扩展属性对象在实体创建时就已存在，
 * 值仍停留在服务端读取本地存档时的那一份。结果是「数据库里的数据已经写进 NBT，
 * 但模组读到的还是本地旧值」，跨服之后吃食物类模组的进度、最大生命一类派生数值
 * 都会与数据库不一致。</p>
 *
 * <p>本类补做两件事：把还原后的 {@code ForgeData} 同步进实时实体（数据层），
 * 再按新的 {@code ForgeData} 重新载入全部扩展属性并重算派生属性（运行时层）。
 * 全部通过反射实现，模组缺失或方法名不一致时保持原行为，不影响其他模块。</p>
 */
public final class PDSRestoreHook {

    /** NBT 中存放 Forge 数据与扩展属性的键 */
    private static final String KEY_FORGE_DATA = "ForgeData";
    /** 扩展属性载入方法的候选名：MCP 名在前，reobf 后的运行时名在后 */
    private static final String[] NAMES_LOAD_NBT = {"loadNBTData", "func_76184_a", "deserializeNBT"};
    /** 扩展属性缓存失效方法的候选名，用于让模组按新数据重算派生数值 */
    private static final String[] NAMES_INVALIDATE = {"invalidateProgressInfo", "invalidateCache", "invalidate"};
    /** Forge 扩展属性接口的类名，用于从实体的多个 Map 字段中认出扩展属性表 */
    private static final String CLASS_EXTENDED_PROPERTIES = "net.minecraftforge.common.IExtendedEntityProperties";
    /** SpiceOfLife 中重算「食物多样性奖励的最大生命」的入口 */
    private static final String CLASS_SPICE_OF_LIFE_HANDLER = "squeek.spiceoflife.foodtracker.MaxHealthHandler";
    /** SpiceOfLife 的进度扩展属性类名 */
    private static final String CLASS_SPICE_OF_LIFE_HISTORY = "squeek.spiceoflife.foodtracker.FoodHistory";

    private static Method method_getEntityData = null;
    private static Field field_extendedProperties = null;
    private static boolean searchedPropertiesField = false;
    private static final Map<Class<?>, Method> CACHE_LOAD_NBT = new HashMap<>();
    private static boolean warnedForgeData = false;
    private static boolean warnedCapture = false;
    private static boolean warnedDerived = false;

    private PDSRestoreHook() {
    }

    /**
     * 把还原数据里的 ForgeData 写进实时实体。
     *
     * <p>就地替换 {@code Entity.getEntityData()} 的内容而不替换对象本身：模组可能持有该
     * 标签的引用，替换对象会让它们继续读到旧数据。行内没有 ForgeData 时不做任何改动，
     * 以免用空数据覆盖服务端刚读入的本地存档数据。</p>
     *
     * @param pPlayer
     *            玩家
     * @param pNBT
     *            刚从数据库还原出的整份玩家 NBT
     */
    public static void syncForgeData(Player pPlayer, Object pNBT) {
        if (pPlayer == null || pNBT == null) return;
        try {
            Object tRestored = NBTUtil.invokeNBTTagCompound_get(pNBT, KEY_FORGE_DATA);
            if (!NBTUtil.isNBTTagCompound(tRestored)) return;

            Object tNMSPlayer = NMSUtil.getNMSPlayer(pPlayer);
            Object tLive = getEntityData(tNMSPlayer);
            if (tLive == null) return;

            Map<String, Object> tLiveMap = NBTUtil.getNBTTagCompoundValue(tLive);
            Map<String, Object> tRestoredMap = NBTUtil.getNBTTagCompoundValue(tRestored);
            if (tLiveMap == null || tRestoredMap == null) return;
            if (tLiveMap.isEmpty() && tRestoredMap.isEmpty()) return;

            // 逐键覆盖而不清空重建：库里的快照可能缺某些键（旧版本保存的行、
            // 或其他模块负责的键），清空重建会把本地存档里正常的数据一并抹掉。
            // 另外逐键取「不更差」的一份：库里的子键若比实时数据空，说明它来自一次
            // 尚未包含该数据的历史保存，此时保留实时数据，避免用残缺快照覆盖完整数据。
            int tApplied = 0;
            int tKept = 0;
            for (Map.Entry<String, Object> sEntry : tRestoredMap.entrySet()) {
                if (sEntry.getValue() == null) continue;
                Object tCurrent = NBTUtil.invokeNBTTagCompound_get(tLive, sEntry.getKey());
                if (isEmptyTag(sEntry.getValue()) && !isEmptyTag(tCurrent)) {
                    tKept++;
                    continue;
                }
                NBTUtil.invokeNBTTagCompound_set(tLive, sEntry.getKey(), sEntry.getValue());
                tApplied++;
            }
            Log.debug("同步 ForgeData 至玩家 " + pPlayer.getName() + "，覆盖键数 " + tApplied + "，保留键数 " + tKept);
        } catch (Throwable exp) {
            if (!warnedForgeData) {
                warnedForgeData = true;
                Log.severe("同步 ForgeData 时发生错误，模组数据可能仍停留在本地存档的值", exp);
            }
        }
    }

    /**
     * 把实时实体上的 ForgeData 写进待保存的 NBT。
     *
     * <p>本插件取玩家数据用的是 {@code EntityPlayer.writeEntityToNBT}，那是原版方法，
     * 只写玩家自身字段；Forge 在 {@code Entity.writeToNBT} 外层才把 {@code ForgeData}
     * 挂到 NBT 上。缺这一步时，扩展属性（食物史、饰品、背包一类）永远进不了数据库，
     * 跨服之后模组读到的是空的。行内为空时不写键，保持与旧数据一致。</p>
     *
     * @param pPlayer
     *            玩家
     * @param pNBT
     *            即将压缩入库的整份玩家 NBT
     */
    public static void captureForgeData(Player pPlayer, Object pNBT) {
        if (pPlayer == null || pNBT == null) return;
        try {
            Object tLive = getEntityData(NMSUtil.getNMSPlayer(pPlayer));
            if (tLive == null) return;
            Map<String, Object> tMap = NBTUtil.getNBTTagCompoundValue(tLive);
            if (tMap == null || tMap.isEmpty()) return;
            NBTUtil.invokeNBTTagCompound_set(pNBT, KEY_FORGE_DATA, tLive);
            Log.debug("收集 ForgeData 到待保存数据（玩家 " + pPlayer.getName() + "），键数 " + tMap.size());
        } catch (Throwable exp) {
            if (!warnedCapture) {
                warnedCapture = true;
                Log.severe("收集 ForgeData 时发生错误，本次保存将缺少模组扩展数据", exp);
            }
        }
    }

    /**
     * 按当前的 ForgeData 重新载入扩展属性，并重算由数据派生的属性。
     *
     * <p>必须在所有数据模块还原完毕后调用：模块之间共用同一个 ForgeData，
     * 逐个模块自行刷新会读到尚未写入完整的数据。</p>
     *
     * @param pPlayer
     *            玩家
     */
    public static void refreshRuntimeState(Player pPlayer) {
        if (pPlayer == null) return;
        Object tNMSPlayer = null;
        try {
            tNMSPlayer = NMSUtil.getNMSPlayer(pPlayer);
        } catch (Throwable exp) {
            return;
        }

        // 只按已知安全的目标刷新，不做通用遍历。
        // 扩展属性的数据位置由各模组自选（星系放在根级 ExtendedInventoryGC、旅行背包放在
        // 根级 wearable/campFireX），无法从注册名推出该传哪个子标签；一旦传错，模组会按空
        // 数据把自己清空，下线时再写回存档即造成永久丢失（1.3.4 曾因此清空星系装备与旅行背包）。
        // 这类数据由 Forge 在登录时按存档自行载入，本插件不介入。
        reloadSpiceOfLifeHistory(pPlayer, tNMSPlayer);
        refreshDerivedState(pPlayer, tNMSPlayer);
    }

    /**
     * 按 ForgeData 里的记录重新载入食物多样性进度。
     *
     * <p>只处理食物多样性：它的进度确实存放在 ForgeData 的 PlayerPersisted 下，
     * 且该模组会自己从 PlayerPersisted 取值，传整份 ForgeData 即可。
     * 其他模组的数据留在各自位置（多数在存档根级），由 Forge 在登录时自行载入。</p>
     */
    private static void reloadSpiceOfLifeHistory(Player pPlayer, Object pNMSPlayer) {
        try {
            Object tHistory = spiceOfLifeHistory(pNMSPlayer);
            if (tHistory == null) return;
            Method tLoad = findLoadMethod(tHistory.getClass());
            if (tLoad == null) return;
            Object tLive = getEntityData(pNMSPlayer);
            if (tLive == null) return;
            tLoad.invoke(tHistory, tLive);
            invalidateCache(tHistory);
            Log.debug("按 ForgeData 重新载入食物多样性进度（玩家 " + pPlayer.getName() + "）");
        } catch (Throwable exp) {
            Log.debug("重新载入食物多样性进度失败：" + exp);
        }
    }

    /**
     * 取玩家已注册的食物多样性扩展属性对象，未安装该模组时返回 null
     */
    private static Object spiceOfLifeHistory(Object pNMSPlayer) {
        try {
            Map<String, Object> tProperties = extendedProperties(pNMSPlayer);
            for (Map.Entry<String, Object> sEntry : tProperties.entrySet()) {
                if (CLASS_SPICE_OF_LIFE_HISTORY.equals(sEntry.getValue().getClass().getName())) {
                    return sEntry.getValue();
                }
            }
        } catch (Throwable ignored) {
            // 取不到即视为无此属性
        }
        return null;
    }

    /**
     * 重新载入全部扩展属性（已停用，保留实现供追溯）
     */
    private static void reloadExtendedProperties(Player pPlayer, Object pNMSPlayer) {
        try {
            Object tLive = getEntityData(pNMSPlayer);
            if (tLive == null) return;

            Map<String, Object> tProperties = extendedProperties(pNMSPlayer);
            if (tProperties.isEmpty()) return;

            int tReloaded = 0;
            for (Map.Entry<String, Object> sEntry : tProperties.entrySet()) {
                Object tProperty = sEntry.getValue();
                if (tProperty == null) continue;
                Method tLoad = findLoadMethod(tProperty.getClass());
                if (tLoad == null) continue;
                // Forge 的约定是传 ForgeData 下与该属性同名的子标签，而不是整份 ForgeData：
                // 星系（GCPlayerStats）等模组只从子标签里读自己的键，收到整份标签时读不到，
                // 会按空数据把自己清空，随后保存再写回库就造成永久丢失。
                // 少数模组（如食物多样性）不读子标签而自己取 PlayerPersisted，
                // 因此子标签缺失时回退为整份标签，保持它们的行为不变。
                Object tSub = NBTUtil.invokeNBTTagCompound_get(tLive, sEntry.getKey());
                Object tArg = tLive;
                if (NBTUtil.isNBTTagCompound(tSub) && !NBTUtil.getNBTTagCompoundValue(tSub).isEmpty()) {
                    tArg = tSub;
                }
                try {
                    tLoad.invoke(tProperty, tArg);
                    // 模组普遍把派生数值缓存在扩展属性对象里，换了数据必须让缓存失效，
                    // 否则随后的重算仍按载入前的进度计算
                    invalidateCache(tProperty);
                    tReloaded++;
                } catch (Throwable exp) {
                    Log.debug("载入扩展属性 " + sEntry.getKey() + " 失败：" + exp);
                }
            }
            if (tReloaded > 0) {
                Log.debug("按 ForgeData 重新载入 " + tReloaded + " 个扩展属性（玩家 " + pPlayer.getName() + "）");
            }
        } catch (Throwable exp) {
            Log.debug("重新载入扩展属性失败：" + exp);
        }
    }

    /**
     * 判断一个 NBT 标签是否没有实际内容（空 compound 或空 list）
     */
    private static boolean isEmptyTag(Object pTag) {
        if (pTag == null) return true;
        try {
            if (NBTUtil.isNBTTagCompound(pTag)) {
                return NBTUtil.getNBTTagCompoundValue(pTag).isEmpty();
            }
        } catch (Throwable ignored) {
            // 判断失败时按非空处理，走正常覆盖
        }
        return false;
    }

    /**
     * 让扩展属性对象里的派生数值缓存失效
     */
    private static void invalidateCache(Object pProperty) {
        for (int i = 0; i < NAMES_INVALIDATE.length; i++) {
            Method tMethod;
            try {
                tMethod = pProperty.getClass().getMethod(NAMES_INVALIDATE[i]);
            } catch (Throwable ignored) {
                continue;// 该模组没有这个入口
            }
            if (tMethod.getParameterTypes().length != 0) continue;
            try {
                tMethod.setAccessible(true);
                tMethod.invoke(pProperty);
            } catch (Throwable exp) {
                Log.debug("清空扩展属性缓存失败：" + exp);
            }
            return;
        }
    }

    /**
     * 重算由玩家数据派生的属性。
     *
     * <p>目前只有 SpiceOfLife 的「食用不同种类食物奖励的最大生命」符合这一特征：它只在
     * 登录与切换维度时按当时的进度施加属性修饰符，数据被外部改写后没有入口会再算一次，
     * 表现为跨服之后血上限回落。这里调用该模组自身的重算方法，与它在登录时调用的是同一个。</p>
     */
    private static void refreshDerivedState(Player pPlayer, Object pNMSPlayer) {
        try {
            Class<?> tHandler;
            try {
                tHandler = Class.forName(CLASS_SPICE_OF_LIFE_HANDLER);
            } catch (ClassNotFoundException exp) {
                return;// 未安装该模组
            }
            Method tUpdate = null;
            Method[] tMethods = tHandler.getMethods();
            for (int i = 0; i < tMethods.length; i++) {
                Method sMethod = tMethods[i];
                if (!Modifier.isStatic(sMethod.getModifiers())) continue;
                Class<?>[] tParams = sMethod.getParameterTypes();
                if (tParams.length != 1) continue;
                if (!tParams[0].isAssignableFrom(NMSUtil.clazz_EntityPlayer)) continue;
                tUpdate = sMethod;
                break;
            }
            if (tUpdate == null) return;
            tUpdate.setAccessible(true);
            Object tResult = tUpdate.invoke(null, pNMSPlayer);
            Log.debug("重算食物多样性的最大生命奖励（玩家 " + pPlayer.getName() + "），结果 " + tResult);
        } catch (Throwable exp) {
            if (!warnedDerived) {
                warnedDerived = true;
                Log.severe("重算派生属性时发生错误，食物多样性奖励的最大生命可能仍不正确", exp);
            }
        }
    }

    /**
     * 取实体的 ForgeData 标签，方法按「无参数并返回 NBTTagCompound」在实体基类上定位
     */
    private static Object getEntityData(Object pNMSPlayer) throws Exception {
        if (method_getEntityData == null) {
            Method[] tMethods = NMSUtil.clazz_NMSEntity.getDeclaredMethods();
            for (int i = 0; i < tMethods.length; i++) {
                Method sMethod = tMethods[i];
                if (sMethod.getParameterTypes().length != 0) continue;
                if (sMethod.getReturnType() != NBTUtil.clazz_NBTTagCompound) continue;
                sMethod.setAccessible(true);
                method_getEntityData = sMethod;
                break;
            }
            if (method_getEntityData == null) return null;
        }
        return method_getEntityData.invoke(pNMSPlayer);
    }

    /**
     * 取实体的扩展属性表。
     *
     * <p>Forge 没有公开「列出全部已注册扩展属性」的接口，只能按字段类型扫描；
     * 为避免认错，要求该 Map 的值确实实现了扩展属性接口。</p>
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> extendedProperties(Object pNMSPlayer) throws Exception {
        if (!searchedPropertiesField) {
            searchedPropertiesField = true;
            Class<?> tExtPropClass = null;
            try {
                tExtPropClass = Class.forName(CLASS_EXTENDED_PROPERTIES);
            } catch (ClassNotFoundException exp) {
                return new LinkedHashMap<>(0);// 非 Forge 环境
            }
            field_extendedProperties = findPropertiesField(pNMSPlayer, tExtPropClass);
        }
        if (field_extendedProperties == null) return new LinkedHashMap<>(0);
        Object tValue = field_extendedProperties.get(pNMSPlayer);
        if (!(tValue instanceof Map)) return new LinkedHashMap<>(0);
        Map<String, Object> tResult = new LinkedHashMap<>();
        for (Map.Entry<?, ?> sEntry : ((Map<?, ?>) tValue).entrySet()) {
            if (sEntry.getKey() == null || sEntry.getValue() == null) continue;
            tResult.put(String.valueOf(sEntry.getKey()), sEntry.getValue());
        }
        return tResult;
    }

    private static Field findPropertiesField(Object pNMSPlayer, Class<?> pExtPropClass) {
        Class<?> tCurrent = pNMSPlayer.getClass();
        while (tCurrent != null && tCurrent != Object.class) {
            Field[] tFields = tCurrent.getDeclaredFields();
            for (int i = 0; i < tFields.length; i++) {
                Field sField = tFields[i];
                if (!Map.class.isAssignableFrom(sField.getType())) continue;
                if (Modifier.isStatic(sField.getModifiers())) continue;
                sField.setAccessible(true);
                try {
                    Object tValue = sField.get(pNMSPlayer);
                    if (!(tValue instanceof Map)) continue;
                    for (Object sOne : ((Map<?, ?>) tValue).values()) {
                        if (sOne != null && pExtPropClass.isInstance(sOne)) return sField;
                    }
                } catch (Throwable ignored) {
                    // 不可访问的字段跳过
                }
            }
            tCurrent = tCurrent.getSuperclass();
        }
        return null;
    }

    /**
     * 找扩展属性的载入方法
     */
    private static Method findLoadMethod(Class<?> pPropertyClass) {
        Method tCached = CACHE_LOAD_NBT.get(pPropertyClass);
        if (tCached != null) return tCached;

        Method tResult = null;
        for (int i = 0; i < NAMES_LOAD_NBT.length && tResult == null; i++) {
            try {
                tResult = pPropertyClass.getMethod(NAMES_LOAD_NBT[i], NBTUtil.clazz_NBTTagCompound);
            } catch (Throwable ignored) {
                // 换下一个候选名
            }
        }
        if (tResult == null) {
            Method[] tMethods = pPropertyClass.getMethods();
            for (int i = 0; i < tMethods.length; i++) {
                Method sMethod = tMethods[i];
                Class<?>[] tParams = sMethod.getParameterTypes();
                if (tParams.length != 1 || tParams[0] != NBTUtil.clazz_NBTTagCompound) continue;
                if (sMethod.getReturnType() != Void.TYPE) continue;
                String tName = sMethod.getName();
                if (tName.startsWith("save")) continue;// 存盘方法
                tResult = sMethod;
                break;
            }
        }
        if (tResult != null) {
            // 模组常把实现类声明为非 public，方法可见但类不可访问，需要放开访问检查
            try {
                tResult.setAccessible(true);
            } catch (Throwable ignored) {
                // 放开失败时保留原样，调用处会按失败处理
            }
        }
        CACHE_LOAD_NBT.put(pPropertyClass, tResult);
        return tResult;
    }
}
