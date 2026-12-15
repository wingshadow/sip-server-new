package com.example.sip.architecture;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 内核依赖方向约束（{@code KERNEL-DESIGN.md} §3.4，3 条）。
 *
 * <p>规则一旦违反即构建失败，防止"顺手 import 一下"把内核重新浸染回 web/engine。
 * 未落位的包（K1 移动前）不在规则范围内，故每条规则都可能暂时匹配 0 个类。
 */
class KernelArchitectureTest {

    private static JavaClasses classes;

    @BeforeAll
    static void importClasses() {
        classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.example.sip");
    }

    /** 规则 1：core 不得依赖 ext / engine / app */
    @Test
    void core_should_not_depend_on_outer_layers() {
        ArchRule rule = noClasses()
                .that().resideInAPackage("com.example.sip.core..")
                .should().dependOnClassesThat()
                .resideInAnyPackage(
                        "com.example.sip.engine..",
                        "com.example.sip.ext..",
                        "com.example.sip.app..")
                .allowEmptyShould(true);
        rule.check(classes);
    }

    /** 规则 2：core 不得依赖宿主 Web 层（内核要能被非 web 装配复用） */
    @Test
    void core_should_not_depend_on_web_layer() {
        ArchRule rule = noClasses()
                .that().resideInAPackage("com.example.sip.core..")
                .should().dependOnClassesThat()
                .resideInAnyPackage(
                        "org.springframework.web..",
                        "jakarta.servlet..")
                .allowEmptyShould(true);
        rule.check(classes);
    }

    /** 规则 3：ext 不得依赖 engine 具体实现（只能经 MediaEngine 接口） */
    @Test
    void ext_should_not_depend_on_engine_implementations() {
        ArchRule rule = noClasses()
                .that().resideInAPackage("com.example.sip.ext..")
                .should().dependOnClassesThat()
                .resideInAPackage("com.example.sip.engine..")
                .allowEmptyShould(true);
        rule.check(classes);
    }

    /** 自检：导入确实生效，且 core 已落位足够类，避免"规则空转"造成假绿 */
    @Test
    void import_should_contain_core_classes() {
        assertTrue(
                classes.contain("com.example.sip.core.media.MediaEngine"),
                "未导入到 core.media.MediaEngine，架构规则是空转的");
        long coreCount = classes.stream()
                .filter(c -> c.getPackageName().startsWith("com.example.sip.core"))
                .count();
        assertTrue(coreCount >= 20,
                "core 包仅 " + coreCount + " 个类，规则 1/2 可能仍在空转");
    }
}
