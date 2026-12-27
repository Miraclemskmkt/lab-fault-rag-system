-- ============================================================================
-- PostgreSQL 基础设施初始化（bootstrap）
--
-- 定位：这是**基础设施初始化脚本**，不是业务迁移脚本。
--   角色、schema、授权、默认权限只在建库/换机时执行一次，由人工或部署脚本调用。
--   Flyway 只负责 labfault 内的业务表结构，不管理角色与 schema。两者严格分开：
--     infrastructure : deploy/postgres/bootstrap.sql                       （本文件）
--     migration      : backend/src/main/resources/db/migration/postgresql （Flyway）
--
-- 幂等性：可重复执行。
--   角色已存在则走 ALTER（校正属性并重置口令），不存在则 CREATE；
--   schema 已存在则只校正 owner；
--   GRANT 与 ALTER DEFAULT PRIVILEGES 本身幂等，重复执行无副作用。
--   注意：重跑会把 lab_vector_migrate 的口令重置为本次环境变量里的值。
--
-- 失败语义（重要）：
--   任一前置检查不通过，脚本必须以**非零退出码**中止，否则自动化调用会把失败当成功。
--   psql 的 \quit 不接受退出码参数（\quit 1 的 "1" 会被忽略、仍返回 0），
--   因此所有中止点统一用 DO 块 RAISE EXCEPTION，配合开头的 ON_ERROR_STOP，
--   使 psql 返回非零（当前实现为 3），且其后语句不会再执行。
--
-- 口令：本文件不含任何口令。
--   执行前把口令放进客户端进程环境变量 PG_MIGRATE_PASSWORD，
--   脚本用 psql 的 \getenv 读取，再以 :'var' 形式插值，
--   因此口令不出现在命令行参数、脚本文件与 Git 中。
--
-- 用法（Windows / PowerShell）：
--   $env:PG_MIGRATE_PASSWORD = <从 deploy\.env 读取，不要手工敲入>
--   docker cp deploy/postgres/bootstrap.sql lab-pgvector:/tmp/bootstrap.sql
--   docker exec -e PGPASSWORD -e PG_MIGRATE_PASSWORD lab-pgvector `
--     psql -U lab -d lab_vector -v ON_ERROR_STOP=1 -f /tmp/bootstrap.sql
--   docker exec lab-pgvector rm -f /tmp/bootstrap.sql
--
-- 前置条件（脚本逐项检查，任一不满足即中止，且不做任何变更）：
--   1. 以超级用户 lab 连接 lab_vector 库（创建角色、转移 schema 所有权需要）
--   2. 以下四项日志参数均为安全值，否则 ALTER ROLE ... PASSWORD 会被写进
--      服务端日志而带出口令：
--        log_statement = none、log_min_duration_statement < 0、
--        log_min_duration_sample < 0、log_transaction_sample_rate = 0
--      （log_min_error_statement 导致的失败路径残余风险见第 0 段说明，
--        该项只记录不阻断）
--   3. 运行账号 lab_app 已存在。本脚本只授权、不创建它，
--      账号与其口令的创建属于另一项初始化职责
-- ============================================================================

\set ON_ERROR_STOP on

-- ---------------------------------------------------------------- 0. 前置检查
SELECT current_database() = 'lab_vector' AS is_target_db \gset
\if :is_target_db
\else
    \echo '错误：本脚本必须在 lab_vector 库上执行'
    DO $$ BEGIN RAISE EXCEPTION 'bootstrap 中止：当前库不是 lab_vector'; END $$;
\endif

SELECT current_setting('is_superuser') = 'on' AS is_super \gset
\if :is_super
\else
    \echo '错误：需要以超级用户（lab）执行，否则无法创建角色与转移 schema 所有权'
    DO $$ BEGIN RAISE EXCEPTION 'bootstrap 中止：当前连接不是超级用户'; END $$;
\endif

\getenv pg_migrate_password PG_MIGRATE_PASSWORD
\if :{?pg_migrate_password}
\else
    \echo '错误：环境变量 PG_MIGRATE_PASSWORD 未设置'
    DO $$ BEGIN RAISE EXCEPTION 'bootstrap 中止：缺少环境变量 PG_MIGRATE_PASSWORD'; END $$;
\endif

SELECT length(:'pg_migrate_password') >= 16 AS pwd_ok \gset
\if :pwd_ok
\else
    \echo '错误：PG_MIGRATE_PASSWORD 长度不足 16 位'
    DO $$ BEGIN RAISE EXCEPTION 'bootstrap 中止：PG_MIGRATE_PASSWORD 长度不足 16 位'; END $$;
\endif

-- 日志安全：本脚本会执行 ALTER ROLE ... PASSWORD，语句里带口令。
-- 能让这条语句落到服务端日志的配置共四项（PostgreSQL 16），必须全部为安全值：
--   log_statement                按语句类型记录              要求 none
--   log_min_duration_statement   达到耗时阈值的语句          要求 < 0
--   log_min_duration_sample      达到阈值语句的采样记录      要求 < 0
--   log_transaction_sample_rate  抽中事务内语句的记录比例    要求 = 0
-- 只检查前两项会漏：后两项同样会记录 SQL 文本，且都可能在默认之外被打开。
--
-- 残余风险（本脚本只记录、不阻断）：log_min_error_statement 为 error 及以上时，
-- 若 ALTER ROLE 本身执行失败，该语句仍会被写进日志并带出口令。
-- 也就是说本脚本保证"成功路径不泄口令"，不保证"失败路径绝不泄口令"。
-- 把该参数压到 panic 属于集群级取舍，未在此强制。
SELECT (current_setting('log_statement') = 'none'
        AND current_setting('log_min_duration_statement')::int < 0
        AND current_setting('log_min_duration_sample')::int < 0
        AND current_setting('log_transaction_sample_rate')::numeric = 0) AS log_safe \gset
\if :log_safe
\else
    \echo '错误：当前日志配置会把带口令的 ALTER ROLE 语句写进服务端日志'
    SELECT current_setting('log_statement')               AS log_statement,
           current_setting('log_min_duration_statement')  AS log_min_duration_statement,
           current_setting('log_min_duration_sample')     AS log_min_duration_sample,
           current_setting('log_transaction_sample_rate') AS log_transaction_sample_rate,
           current_setting('log_min_error_statement')     AS log_min_error_statement;
    \echo '要求 log_statement = none、log_min_duration_statement < 0、'
    \echo '     log_min_duration_sample < 0、log_transaction_sample_rate = 0，再执行本脚本。'
    DO $$ BEGIN RAISE EXCEPTION 'bootstrap 中止：日志配置不安全，执行改口令语句可能泄露口令'; END $$;
\endif

-- 说明：本脚本不修改任何日志参数，只做检查与拒绝。

-- ------------------------------ 1.0 角色存在性与成员关系前置检查（不满足即中止，不做任何变更）
-- 覆盖两个角色，规则必须一起维护：
--   lab_vector_migrate : 迁移账号，对 labfault 有 DDL 能力，由本脚本创建或校正
--   lab_app            : 运行账号，只应有 USAGE + DML，必须**已存在**，本脚本不创建它
-- ALTER ROLE 只校正属性与口令，不会清除已有的角色成员关系。
-- 若账号曾被授予别的角色，它会继承对方权限，实际能力会超出本脚本声明的范围，
-- 此时 rolsuper/rolcreatedb 等属性全为 false 也不能证明它是低权限的。
-- 这里只检查、只拒绝，绝不自动 GRANT/REVOKE：成员关系可能是有意配置的，
-- 盲目撤销会破坏别处依赖，也可能撤错对象。
-- 放在角色创建/改属性、建 schema、授权之前，保证被拒绝时脚本尚未改动任何东西。
-- 用 join pg_roles 按名字匹配而非 'name'::regrole，角色不存在时计数自然为 0、不会转换报错。
SELECT
    EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lab_vector_migrate') AS migrate_exists,
    EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lab_app')            AS app_exists,
    (SELECT count(*) > 0 FROM pg_auth_members m
        JOIN pg_roles r ON r.oid = m.member
       WHERE r.rolname = 'lab_vector_migrate')                            AS migrate_has_membership,
    (SELECT count(*) > 0 FROM pg_auth_members m
        JOIN pg_roles r ON r.oid = m.member
       WHERE r.rolname = 'lab_app')                                       AS app_has_membership
\gset

-- 运行账号必须先存在。否则本脚本会先建 schema、改 owner，直到 GRANT ... TO lab_app
-- 才因角色不存在而失败，留下做了一半的初始化。
\if :app_exists
\else
    \echo ''
    \echo '错误：运行账号 lab_app 不存在'
    \echo '本脚本只初始化迁移账号与 schema 授权，不创建业务运行账号（其口令属于另一项初始化职责）。'
    \echo '请先创建 lab_app，再执行本脚本。'
    DO $$ BEGIN RAISE EXCEPTION 'bootstrap 中止：运行账号 lab_app 不存在'; END $$;
\endif

\if :migrate_has_membership
    \echo ''
    \echo '错误：lab_vector_migrate 已属于其他角色，权限可能超出本脚本声明的范围'
    \echo '当前成员关系（member_of / admin_option）：'
    SELECT r.rolname AS member_of, m.admin_option
    FROM pg_auth_members m
    JOIN pg_roles r ON r.oid = m.roleid
    WHERE m.member = (SELECT oid FROM pg_roles WHERE rolname = 'lab_vector_migrate')
    ORDER BY r.rolname;
    \echo '请人工确认后撤销不应存在的成员关系，再重新执行本脚本。本脚本不会自动 REVOKE。'
    DO $$ BEGIN RAISE EXCEPTION 'bootstrap 中止：迁移账号 lab_vector_migrate 存在非预期角色成员关系'; END $$;
\endif

\if :app_has_membership
    \echo ''
    \echo '错误：lab_app 已属于其他角色，权限可能超出本脚本声明的范围'
    \echo '当前成员关系（member_of / admin_option）：'
    SELECT r.rolname AS member_of, m.admin_option
    FROM pg_auth_members m
    JOIN pg_roles r ON r.oid = m.roleid
    WHERE m.member = (SELECT oid FROM pg_roles WHERE rolname = 'lab_app')
    ORDER BY r.rolname;
    \echo '请人工确认后撤销不应存在的成员关系，再重新执行本脚本。本脚本不会自动 REVOKE。'
    DO $$ BEGIN RAISE EXCEPTION 'bootstrap 中止：运行账号 lab_app 存在非预期角色成员关系'; END $$;
\endif

-- ------------------------------------------------------------ 1. 迁移角色（幂等）
-- 只给登录能力，不给任何管理级属性
\if :migrate_exists
    ALTER ROLE lab_vector_migrate WITH LOGIN PASSWORD :'pg_migrate_password'
        NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
\else
    CREATE ROLE lab_vector_migrate WITH LOGIN PASSWORD :'pg_migrate_password'
        NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
\endif

-- ---------------------------------------------------------------- 2. Schema（幂等）
CREATE SCHEMA IF NOT EXISTS labfault;
ALTER SCHEMA labfault OWNER TO lab_vector_migrate;

-- ------------------------------------------------------ 3. Schema 级授权（幂等）
-- 迁移账号需要连接权限
GRANT CONNECT ON DATABASE :"DBNAME" TO lab_vector_migrate;
-- public 的 USAGE 仅为让迁移账号能解析 public.vector 类型；
-- 不改变 public 的定义，不触碰 pgvector 扩展本身，也不给 CREATE
GRANT USAGE ON SCHEMA public TO lab_vector_migrate;
-- 运行账号只拿 USAGE，不给 CREATE：应用永远不能自行建表
GRANT USAGE ON SCHEMA labfault TO lab_app;

-- ----------------------------------------------- 4. 已有对象授权（幂等，空 schema 时为空操作）
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA labfault TO lab_app;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA labfault TO lab_app;

-- ---------------------------------------------------- 5. 未来对象的默认权限（关键）
-- 必须 FOR ROLE lab_vector_migrate。
-- 之前针对 lab 配置的默认权限只对 lab 自己创建的对象生效，覆盖不到迁移账号建的表。
ALTER DEFAULT PRIVILEGES FOR ROLE lab_vector_migrate IN SCHEMA labfault
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO lab_app;
ALTER DEFAULT PRIVILEGES FOR ROLE lab_vector_migrate IN SCHEMA labfault
    GRANT USAGE, SELECT ON SEQUENCES TO lab_app;

-- ------------------------------------------------- 6. 结果回显（不含任何口令）
\echo ''
\echo '=== 角色属性 ==='
SELECT rolname AS role, rolsuper, rolinherit, rolcreaterole, rolcreatedb, rolcanlogin, rolbypassrls
FROM pg_roles WHERE rolname = 'lab_vector_migrate';

\echo '=== Schema 归属 ==='
SELECT nspname AS schema_name, pg_get_userbyid(nspowner) AS owner
FROM pg_namespace WHERE nspname = 'labfault';

\echo '=== lab_app 在 labfault 的权限（create 必须为 false） ==='
SELECT has_schema_privilege('lab_app', 'labfault', 'USAGE')  AS can_usage,
       has_schema_privilege('lab_app', 'labfault', 'CREATE') AS can_create;

\echo '=== 针对迁移账号的默认权限 ==='
SELECT defaclrole::regrole AS creator,
       defaclnamespace::regnamespace AS target_schema,
       defaclobjtype AS obj_type,
       defaclacl AS acl
FROM pg_default_acl
WHERE defaclrole = 'lab_vector_migrate'::regrole
ORDER BY defaclobjtype;
