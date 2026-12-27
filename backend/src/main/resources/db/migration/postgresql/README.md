# PostgreSQL 迁移脚本目录

Flyway 实例：`vectorFlyway`（见 `com.gzu.labfault.config.FlywayConfig`）

| 项 | 值 |
| --- | --- |
| 数据库 | `lab_vector`（PostgreSQL 16.16 + pgvector 1.0.0） |
| 迁移账号 | `lab_vector_migrate`（`labfault` schema 所有者，非超管，无 CREATE ROLE/DB） |
| 受管 schema | `labfault`（`defaultSchema` 与 `schemas` 都只写它） |
| 历史表 | `lab_vector.labfault.flyway_schema_history` |
| 起始版本 | `V1`，不从 baseline 开始 |

## 两条硬规则

**1. 向量类型必须显式写 `public.vector(n)`。**

pgvector 扩展装在 `public`，而 pgvector 是扩展类型、没有安装进 `labfault`。本项目当前 Flyway 配置
把迁移连接的 `search_path` 以 `labfault` 为主要解析路径，此时裸写 `vector(768)` 会直接报
`type "vector" does not exist`（已实测）。不要用 `SET search_path` 去绕，那会让迁移脚本
依赖会话状态，换客户端就不成立。

**2. 业务对象必须显式写 `labfault.` 前缀。**

`schemas=labfault` 只说明 Flyway 把 `labfault` 当作受管 schema，不会把脚本里未限定 schema 的
对象强行重定向过去。脚本里一律写全名：

```sql
CREATE TABLE labfault.t_device (
    id          bigserial PRIMARY KEY,
    name        varchar(128) NOT NULL,
    embedding   public.vector(768)
);
```

## 其他约定

- `public` 不纳入 Flyway 管理，本目录脚本不得创建、修改、删除 `public` 下的任何对象。
- 不创建视图、触发器、存储过程、函数；复杂查询交给应用层。
- 所有对象名全小写蛇形；文件名全小写。
- `V` 版本只增不改，已执行过的脚本不得修改。

## 迁移范围（当前阶段）

本目录**暂时留空**。表结构等 SRS 数据模型定稿后再落地，现阶段只验证迁移机制。
