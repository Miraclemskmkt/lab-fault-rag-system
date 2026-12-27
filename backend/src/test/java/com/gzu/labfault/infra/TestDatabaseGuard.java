package com.gzu.labfault.infra;

import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 测试环境身份校验：把“测试必须在隔离环境里跑”这条规则做成可执行、可单测的纯函数。
 *
 * <p>背景（工作包 6 整体审查，P1-1 / P1-2 / P1-4）：只靠 PowerShell 脚本注入环境变量，
 * 不足以保证隔离。测试类可能被 IDE、Maven 或别的脚本单独启动，那时没有任何前置检查。
 * 因此校验必须在两个层面同时存在：</p>
 *
 * <ol>
 *   <li><b>脚本侧</b>：执行任何数据库管理 SQL 之前校验标识符（{@code scripts/lib/env-loader.ps1}）；</li>
 *   <li><b>Java 侧</b>：连接建立之后再查一次实际库名（{@code SELECT DATABASE()} /
 *       {@code current_database()}）。配置写着测试库，不等于 JDBC 真的连到了测试库。</li>
 * </ol>
 *
 * <p>本类只做字符串判断，不接触数据库，因此可以逐条单元测试
 * （见 {@code TestDatabaseGuardTest}）。约定：返回 {@code null} 表示通过，
 * 返回非空字符串表示拒绝原因。</p>
 */
final class TestDatabaseGuard {

    /** 测试专用库的统一前缀。看到这个前缀就应当理解为“可以被清空的库”。 */
    static final String TEST_DATABASE_PREFIX = "lab_it_";

    /** MySQL 数据库名：字母、数字、下划线，长度上限 64。 */
    private static final Pattern MYSQL_DATABASE_NAME = Pattern.compile("[A-Za-z0-9_]{1,64}");

    /** MySQL 账号名：字母、数字、下划线，长度上限 32（MySQL user 列宽）。 */
    private static final Pattern MYSQL_ACCOUNT_NAME = Pattern.compile("[A-Za-z0-9_]{1,32}");

    /** PostgreSQL 标识符：小写字母或下划线开头，之后小写字母/数字/下划线，长度上限 63。 */
    private static final Pattern PG_IDENTIFIER = Pattern.compile("[a-z_][a-z0-9_]{0,62}");

    /** 临时 schema：it_fw_ 前缀 + 小写字母/数字/下划线。 */
    private static final Pattern PG_TEMP_SCHEMA = Pattern.compile("it_fw_[a-z0-9_]{1,50}");

    private static final int MYSQL_IDENTIFIER_MAX = 64;

    private static final int PG_IDENTIFIER_MAX = 63;

    private TestDatabaseGuard() {
    }

    // ------------------------------------------------------------------
    // MySQL 测试库
    // ------------------------------------------------------------------

    /**
     * 校验“这个库能不能被当成测试库来清空”。
     *
     * <p>四项缺一不可：非空、符合标识符规则、带 {@code lab_it_} 前缀、与业务库不同名
     * （忽略大小写）。最后一项是本次审查的核心：库名写对了也不能默认它安全，
     * {@code MYSQL_IT_DATABASE} 一旦被写成业务库名，清表就等于删业务数据。</p>
     */
    static String testDatabaseViolation(String itDatabase, String businessDatabase) {
        if (itDatabase == null || itDatabase.isBlank()) {
            return "MYSQL_IT_DATABASE 未配置";
        }
        String trimmed = itDatabase.strip();
        if (!trimmed.equals(itDatabase)) {
            return "测试库名首尾含空白字符";
        }
        if (!MYSQL_DATABASE_NAME.matcher(itDatabase).matches()) {
            return "测试库名只允许字母、数字、下划线，长度 1-" + MYSQL_IDENTIFIER_MAX;
        }
        // 先判同名再判前缀：一个库名叫 lab_fault 时，最该报的是"这是业务库"，而不是"缺前缀"
        if (businessDatabase == null || businessDatabase.isBlank()) {
            return "无法确认业务库名（MYSQL_DATABASE 未配置），不能证明测试库与业务库相互隔离";
        }
        // 业务库名不做自动 strip：配置里带首尾空白本身就是异常状态。
        // 本函数的原则是"证明不了隔离就不许清库"，替调用方纠正配置等于掩盖问题。
        if (!businessDatabase.strip().equals(businessDatabase)) {
            return "业务库名首尾含空白字符（MYSQL_DATABASE 配置异常），无法可靠确认隔离，拒绝清空";
        }
        if (itDatabase.equalsIgnoreCase(businessDatabase)) {
            return "测试库不得与业务库同名（" + itDatabase + "），拒绝清空";
        }
        if (!itDatabase.toLowerCase(Locale.ROOT).startsWith(TEST_DATABASE_PREFIX)) {
            return "测试库名必须以 " + TEST_DATABASE_PREFIX + " 开头";
        }
        return null;
    }

    /** MySQL 表名：清理前逐张校验，避免把查询结果里的异常名字拼进 DROP。 */
    static String mysqlTableViolation(String tableName) {
        if (tableName == null || tableName.isBlank()) {
            return "表名为空";
        }
        if (!MYSQL_DATABASE_NAME.matcher(tableName).matches()) {
            return "表名只允许字母、数字、下划线，长度 1-" + MYSQL_IDENTIFIER_MAX;
        }
        return null;
    }

    /** MySQL 账号名，用于脚本侧与 Java 侧的同一套规则（账号不是库名，长度上限不同）。 */
    static String mysqlAccountViolation(String account) {
        if (account == null || account.isBlank()) {
            return "MySQL 账号名为空";
        }
        if (!MYSQL_ACCOUNT_NAME.matcher(account).matches()) {
            return "MySQL 账号名只允许字母、数字、下划线，长度 1-32";
        }
        return null;
    }

    // ------------------------------------------------------------------
    // PostgreSQL
    // ------------------------------------------------------------------

    /**
     * PostgreSQL 标识符（schema 名、角色名）。
     *
     * <p>不加引号时 PG 会把未加引号的标识符折叠成小写，因此这里只接受小写：
     * 大写名一旦进入 {@code CREATE SCHEMA ... AUTHORIZATION}，实际建出来的对象名
     * 与代码里的字符串不一致，后续查询会静默落空。</p>
     */
    static String pgIdentifierViolation(String identifier, String label) {
        if (identifier == null || identifier.isBlank()) {
            return label + " 为空";
        }
        if (!identifier.equals(identifier.strip())) {
            return label + " 首尾含空白字符";
        }
        if (identifier.length() > PG_IDENTIFIER_MAX) {
            return label + " 长度超过 PostgreSQL 标识符上限 " + PG_IDENTIFIER_MAX;
        }
        if (!PG_IDENTIFIER.matcher(identifier).matches()) {
            return label + " 只允许小写字母、数字、下划线，且不能以数字开头";
        }
        return null;
    }

    /** 临时 schema 名：必须带 {@code it_fw_} 前缀，并通过标识符规则。 */
    static String tempSchemaViolation(String schema) {
        String identifierViolation = pgIdentifierViolation(schema, "临时 schema 名");
        if (identifierViolation != null) {
            return identifierViolation;
        }
        if (!PG_TEMP_SCHEMA.matcher(schema).matches()) {
            return "临时 schema 名必须以 it_fw_ 开头，且只含小写字母、数字、下划线，长度不超过 56";
        }
        return null;
    }

    /**
     * 生成唯一的临时 schema 名：{@code it_fw_<后缀>_<8 位随机>}。
     *
     * <p>唯一性是安全前提。以前按固定后缀（{@code first}、{@code fail}……）命名，
     * 再在创建前 {@code DROP SCHEMA IF EXISTS ... CASCADE}，等于一旦库里有同名 schema，
     * 测试会先把它的对象全部删掉。改成随机后缀后，创建前只做“存在即失败”，永不删除既有对象。</p>
     */
    static String newTempSchemaName(String suffix) {
        String clean = suffix == null ? "" : suffix.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "");
        if (clean.isEmpty()) {
            clean = "tmp";
        }
        if (clean.length() > 20) {
            clean = clean.substring(0, 20);
        }
        String random = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        return "it_fw_" + clean + "_" + random;
    }
}
