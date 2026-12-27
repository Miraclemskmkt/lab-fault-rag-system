# MySQL 迁移脚本目录

Flyway 实例：`businessFlyway`（见 `com.gzu.labfault.config.FlywayConfig`）

| 项 | 值 |
| --- | --- |
| 数据库 | `lab_fault`（MySQL 8.4） |
| 迁移账号 | `lab_migrate`（有 CREATE/DROP/ALTER/INDEX/REFERENCES，无 CREATE VIEW/TRIGGER/ROUTINE） |
| 历史表 | `lab_fault.flyway_schema_history` |
| 起始版本 | `V1`，不从 baseline 开始 |
| 文件命名 | `V<版本>__<小写下划线描述>.sql` |

## 命名与写法约定

- 所有库、表、字段、索引名使用**全小写蛇形**命名。当前容器 `lower_case_table_names=2`
  （数据目录 9p 挂载所致），生产 Linux 为 `0`，只有全小写才能在两边一致。
- 迁移 SQL 文件名全小写。
- 不创建视图、触发器、存储过程、函数：迁移范围只含表、索引、主键/唯一约束、外键和必要的字段变更。
- 每个迁移脚本只做一件可描述的事，`V` 版本号只增不改；已执行过的脚本不得修改内容，
  需要变更请新增下一个版本。

## 迁移范围（当前阶段）

本目录**暂时留空**。表结构要等 SRS 数据库模型定稿后再落地，现阶段只验证迁移机制本身。
不要把设备、工单、知识库等正式业务表提前塞进来。
