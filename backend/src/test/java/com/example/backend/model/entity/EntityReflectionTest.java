package com.example.backend.model.entity;

import org.apache.ibatis.reflection.DefaultReflectorFactory;
import org.apache.ibatis.reflection.MetaClass;
import org.apache.ibatis.reflection.MetaObject;
import org.apache.ibatis.reflection.ReflectorFactory;
import org.apache.ibatis.reflection.SystemMetaObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 实体「可被 MyBatis 读取」的守门测试。
 * <p>
 * 存在的理由是一次真实的静默故障：{@link AiConversationLog} 里曾经同时存在
 * <pre>
 *   Integer getSafetyCheckPassed()          // Lombok 为 Integer 字段生成
 *   boolean isSafetyCheckPassed()           // 手写的 boolean 重载
 * </pre>
 * 同一个属性有两个返回类型互不兼容的 getter。MyBatis 的 Reflector 遇到这种冲突时，
 * 会把这个属性的 invoker 换成 {@code AmbiguousMethodInvoker}，之后<b>任何一次读取</b>
 * 该属性都会抛 {@code ReflectionException: Illegal overloaded getter method with
 * ambiguous type}。而 {@code AiConversationLogServiceImpl.saveLog} 把异常 catch 成一行
 * 日志，对外只表现为「对话历史永远是空的」，不报错、不告警，因此长期无人察觉。
 * <p>
 * <b>关键坑（写这个测试时踩过）：这个异常是懒抛的</b>——{@code new Reflector(clazz)} 与
 * {@code MetaClass.forClass(...)} 都不会抛，因为构造阶段只是登记了一个会抛的 invoker。
 * 只断言「能构造出 MetaClass」的测试，在缺陷存在时依然是绿的，等于没测。
 * 必须真的把每个属性读一遍。
 * <p>
 * 这类问题没有任何编译期信号，所以在这里把「所有 BaseEntity 子类的属性都读得出来」
 * 固化成断言。用类路径扫描而不是硬编码清单，新增实体自动纳入守护范围。
 */
class EntityReflectionTest {

    private static final String ENTITY_PACKAGE = "com.example.backend.model.entity";

    /** MyBatis 默认的 Reflector 工厂；歧义异常正是构建 Reflector 时抛出的。 */
    private static final ReflectorFactory REFLECTOR_FACTORY = new DefaultReflectorFactory();

    /**
     * 扫描实体包下所有 BaseEntity 子类。用类路径扫描而不是硬编码清单，
     * 这样以后新增实体自动纳入守护范围，不用回来改测试。
     */
    private static List<Class<?>> scanEntities() {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AssignableTypeFilter(BaseEntity.class));

        List<Class<?>> found = new ArrayList<>();
        for (BeanDefinition definition : scanner.findCandidateComponents(ENTITY_PACKAGE)) {
            String className = definition.getBeanClassName();
            if (className == null || className.equals(BaseEntity.class.getName())) {
                continue;
            }
            try {
                found.add(Class.forName(className));
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("实体类无法加载: " + className, e);
            }
        }
        return found;
    }

    @Test
    @DisplayName("扫描本身必须能扫到实体，否则下面的断言会变成空跑")
    void scanFindsEntities() {
        List<Class<?>> entities = scanEntities();
        assertFalse(entities.isEmpty(), "实体包扫描结果为空，守护测试形同虚设，请检查包名");
        assertTrue(entities.contains(AiConversationLog.class), "至少应扫到 AiConversationLog");
    }

    @Test
    @DisplayName("每个实体的属性都必须真能读出来（歧义 getter 只有读的时候才抛）")
    void everyEntityGetterIsInvocable() {
        List<Class<?>> entities = scanEntities();
        assertFalse(entities.isEmpty(), "实体包扫描结果为空");

        List<String> failures = new ArrayList<>();
        for (Class<?> entity : entities) {
            Object instance;
            try {
                instance = entity.getDeclaredConstructor().newInstance();
            } catch (ReflectiveOperationException e) {
                failures.add(entity.getSimpleName() + " 无法实例化（MyBatis 需要无参构造）: " + e.getMessage());
                continue;
            }
            try {
                MetaClass metaClass = MetaClass.forClass(entity, REFLECTOR_FACTORY);
                MetaObject metaObject = SystemMetaObject.forObject(instance);
                // 关键：必须真的调用 getter。
                // MyBatis 的 Reflector.addGetMethod 遇到歧义 getter 时并不当场抛，
                // 而是塞一个 AmbiguousMethodInvoker 进方法表，等到 invoke 那一刻才抛
                // ReflectionException。只构造 Reflector 是抓不到的——这一点踩过坑：
                // 最初只断言「能构造出 MetaClass」，结果注入缺陷后测试依然是绿的。
                for (String property : metaClass.getGetterNames()) {
                    metaObject.getValue(property);
                }
            } catch (RuntimeException e) {
                failures.add(entity.getSimpleName() + " 读属性时抛出 "
                        + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }

        assertTrue(failures.isEmpty(),
                "以下实体的属性无法被 MyBatis 读取，会导致 INSERT/SELECT 静默失败：\n  - "
                        + String.join("\n  - ", failures));
    }

    @Test
    @DisplayName("BaseEntity 的字段在每个子类上都可读写，MyMetaObjectHandler 才填得进去")
    void baseEntityFieldsAreWritable() {
        List<Class<?>> entities = scanEntities();
        assertFalse(entities.isEmpty(), "实体包扫描结果为空");

        List<String> failures = new ArrayList<>();
        for (Class<?> entity : entities) {
            MetaClass metaClass = MetaClass.forClass(entity, REFLECTOR_FACTORY);
            // updatedAt 必须可写：MyMetaObjectHandler.insertFill 靠 hasSetter("updatedAt")
            // 决定是否填充，而填充后该列会进入 INSERT 语句——表里没有这列就会报
            // Unknown column 'updated_at'（ai_conversation_log 曾如此，见 V12）
            if (!metaClass.hasSetter("updatedAt")) {
                failures.add(entity.getSimpleName() + " 缺少 updatedAt 的 setter");
            }
            for (String field : List.of("id", "createdAt", "deleted")) {
                if (!metaClass.hasGetter(field) || !metaClass.hasSetter(field)) {
                    failures.add(entity.getSimpleName() + " 的 " + field + " 读写器不完整");
                }
            }
        }

        assertTrue(failures.isEmpty(), "以下实体缺少 BaseEntity 约定的字段读写器：\n  - "
                + String.join("\n  - ", failures));
    }

    @Test
    @DisplayName("safetyCheckPassed 只能有一套读写器（回归：曾有一对 boolean 重载）")
    void safetyCheckPassedHasSingleAccessorPair() {
        AiConversationLog entity = new AiConversationLog();

        assertFalse(entity.hasPassedSafetyCheck(), "默认值应为未标记通过");

        entity.setSafetyCheckPassed(1);
        assertTrue(entity.hasPassedSafetyCheck(), "设为 1 后应判定为通过");

        entity.setSafetyCheckPassed(0);
        assertFalse(entity.hasPassedSafetyCheck(), "设为 0 后应判定为未通过");
    }
}
