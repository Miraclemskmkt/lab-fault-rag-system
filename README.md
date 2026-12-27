# 基于 RAG 的高校实验室设备故障诊断与工单系统

面向高校实验室设备管理的毕业设计项目：以 RAG 检索增强生成为核心，把设备故障现象、历史维修记录、厂商手册等资料接入大模型，辅助故障诊断，并生成、流转、归档维修工单。

当前阶段：**工程骨架已完成，前后端连通验证通过**。业务功能尚未开发。

## 技术栈

版本已冻结，开发期间不随意升级大版本。

| 层次 | 技术 | 版本 |
|---|---|---|
| 后端语言 | Java（Temurin） | 21 LTS |
| 后端框架 | Spring Boot | 4.1.4 |
| 构建工具 | Maven | 3.9.16 |
| 前端框架 | Vue | 3.5 |
| 前端语言 | TypeScript | 5.9 |
| 构建工具 | Vite | 8.4 |
| UI 组件库 | Element Plus | 2.14 |
| 业务数据库 | MySQL | 8.4 |
| 向量库 | PostgreSQL + pgvector | 16 + 1.0 |
| 容器 | Docker Desktop + Compose | 4.103 / v5.8 |

待定（引入时再锁定）：LangChain4j 具体版本、通义千问模型与 Embedding 型号、Rerank 服务、Redis / MinIO / RabbitMQ。

## 目录结构

```
基于RAG的高校实验室设备故障诊断与工单系统/
├── backend/          Java 后端（Spring Boot 4.1 + Java 21）
│   ├── src/
│   ├── pom.xml
├── frontend/         Vue 前端（Vite + TypeScript + Element Plus）
│   ├── src/
│   ├── package.json
├── deploy/           部署配置
│   ├── docker-compose.yml
│   ├── .env          本地实际配置（不进版本库）
│   ├── .env.example  配置模板
│   └── data/         容器数据卷（mysql/、pg/，不进版本库）
├── docs/             项目文档
│   ├── SRS/          需求规格说明书
│   ├── API/          接口文档
│   └── architecture/ 架构与数据库设计
├── scripts/          开发辅助脚本
├── .gitignore
└── README.md
```

## 端口一览

| 服务 | 端口 | 说明 |
|---|---|---|
| 前端开发服务器 | 5173 | Vite，仅监听 localhost |
| 后端 | 8080 | Spring Boot |
| MySQL | 3307 | 容器 3306 映射到宿主 3307 |
| PostgreSQL | 5433 | 容器 5432 映射到宿主 5433 |

数据库账号与口令只存在于本地 `deploy/.env`（不入版本库）。应用侧使用低权限账号 `lab_app`，建表迁移用 `lab_migrate`，root 仅限容器内运维。首次搭建时按 `deploy/.env.example` 复制并填写自己的口令，模板中不含任何真实密码。

## 启动步骤

### 1. 启动数据库

```powershell
.\scripts\db-up.ps1
```

等两个容器变成 `healthy`：

```powershell
docker ps
```

### 2. 启动后端

```powershell
.\scripts\start-backend.ps1
```

看到 `Started LabFaultApplication` 后访问 <http://localhost:8080/api/ping>，应返回：

```json
{"status":"ok","service":"lab-fault-backend","time":"2026-12-26 04:57:09"}
```

### 3. 启动前端

```powershell
.\scripts\start-frontend.ps1
```

打开 <http://localhost:5173>，页面显示「后端连通性：已连接」。

> Vite 8 默认只监听 `localhost`（IPv6 的 `::1`），用 `127.0.0.1` 访问会被拒绝，这是正常现象。

### 关闭服务

```powershell
.\scripts\db-down.ps1     # 停数据库，数据保留
```

前后端在各自终端按 `Ctrl + C` 停止。

## 开发环境路径

| 组件 | 路径 |
|---|---|
| JDK 21 | `D:\Dev\jdk-21` |
| Maven | `D:\Dev\maven-3.9`（本地仓库 `D:\Dev\m2-repo`） |
| Node.js 26 | `D:\Program Files\nvm\nodejs` |
| Docker | 程序 `D:\Dev\Docker`，数据 `D:\Dev\docker-data` |
| WSL Ubuntu | `D:\Dev\wsl` |

## 常见问题

**拉取镜像超时**：Docker Hub 直连不通，需用镜像站拉取后打回标准标签。

```powershell
docker pull docker.m.daocloud.io/library/mysql:8.4
docker tag docker.m.daocloud.io/library/mysql:8.4 mysql:8.4
```

**`docker-credential-desktop` 找不到**：当前终端 PATH 缺少 Docker 的 bin 目录，脚本里已自动补 `D:\Dev\Docker\resources\bin`。

**前端能打开但显示「未连接」**：后端没起，或 8080 被占用。

## 文档

- `docs/SRS/` —— 需求规格说明书（当前 V1.6，第七轮修订未完成）
- `docs/API/` —— 接口文档
- `docs/architecture/` —— 架构与数据库设计
- `deploy/环境说明.md` —— 本机环境安装记录与验证结果

## 后续开发顺序

1. 数据库表设计（设备、故障、工单、知识库文档、会话）
2. 后端基础模块：设备管理、工单 CRUD
3. 前端页面：设备列表、工单列表与详情
4. 接入 LangChain4j，做文档向量化与检索
5. 故障诊断对话与工单自动生成闭环
