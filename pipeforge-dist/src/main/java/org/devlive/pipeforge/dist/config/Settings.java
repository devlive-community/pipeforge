/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.dist.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/** Every setting of the master and worker processes; the configuration reference is generated from it. */
public final class Settings {

    private static final Map<String, Setting> ALL = new LinkedHashMap<>();

    // conf/pipeforge.yaml: the whole cluster
    public static final Setting CLUSTER_NAME = define(
            "cluster.name",
            "pipeforge",
            Setting.Type.STRING,
            "default",
            false,
            "The name of the cluster, shown in the logs; the masters of one cluster compete for its leader lease in the metastore.",
            "集群名，显示在日志中；同一个集群的 Master 在元数据库中竞争它的主 Master 租约。");
    public static final Setting CLUSTER_TOKEN = define(
            "cluster.token",
            "pipeforge",
            Setting.Type.STRING,
            null,
            true,
            "The shared token every process presents to the others; processes with another token are refused. Use a long random value and keep it secret.",
            "每个进程向其他进程出示的共享令牌；令牌不同的进程会被拒绝。请使用较长的随机值并妥善保密。");
    public static final Setting TLS_ENABLED = define(
            "security.tls.enabled",
            "pipeforge",
            Setting.Type.BOOLEAN,
            "false",
            false,
            "Encrypt the RPC between the processes with TLS; the key store and the trust store are then required.",
            "用 TLS 加密进程之间的 RPC；开启后必须提供密钥库和信任库。");
    public static final Setting TLS_KEY_STORE = define(
            "security.tls.key-store",
            "pipeforge",
            Setting.Type.STRING,
            null,
            false,
            "The PKCS#12 key store with the certificate this process presents.",
            "本进程出示的证书所在的 PKCS#12 密钥库。");
    public static final Setting TLS_KEY_STORE_PASSWORD = define(
            "security.tls.key-store-password",
            "pipeforge",
            Setting.Type.STRING,
            "",
            false,
            "The password of the key store.",
            "密钥库的密码。");
    public static final Setting TLS_TRUST_STORE = define(
            "security.tls.trust-store",
            "pipeforge",
            Setting.Type.STRING,
            null,
            false,
            "The PKCS#12 trust store with the certificates of the other processes.",
            "其他进程的证书所在的 PKCS#12 信任库。");
    public static final Setting TLS_TRUST_STORE_PASSWORD = define(
            "security.tls.trust-store-password",
            "pipeforge",
            Setting.Type.STRING,
            "",
            false,
            "The password of the trust store.",
            "信任库的密码。");
    public static final Setting CHECKPOINT_DIR = define(
            "checkpoint.dir",
            "pipeforge",
            Setting.Type.STRING,
            null,
            false,
            "Where checkpoints are kept, the same for every master and worker: a directory (on NFS, mounted at the same path everywhere) or s3://bucket/prefix. Each process checks at its start that it can write, read and delete there. Without it, runs keep no checkpoints.",
            "保存 checkpoint 的位置，所有 Master 和 Worker 相同：一个目录（使用 NFS 时在每台机器上挂载到相同的路径），或者 s3://bucket/prefix。每个进程启动时检查能否在那里写入、读取和删除。不设置时运行不保存 checkpoint。");
    public static final Setting CHECKPOINT_S3_ENDPOINT = define(
            "checkpoint.s3.endpoint",
            "pipeforge",
            Setting.Type.STRING,
            "",
            false,
            "The endpoint of S3-compatible storage, such as OSS, COS or MinIO; empty for AWS S3.",
            "S3 兼容存储（例如 OSS、COS、MinIO）的端点；使用 AWS S3 时留空。");
    public static final Setting CHECKPOINT_S3_REGION = define(
            "checkpoint.s3.region",
            "pipeforge",
            Setting.Type.STRING,
            "us-east-1",
            false,
            "The region of the bucket.",
            "存储桶所在的区域。");
    public static final Setting CHECKPOINT_S3_PATH_STYLE = define(
            "checkpoint.s3.path-style",
            "pipeforge",
            Setting.Type.BOOLEAN,
            "false",
            false,
            "Address the bucket in the path (endpoint/bucket/key) instead of the host name, as most S3-compatible storage wants.",
            "在路径中指定存储桶（endpoint/bucket/key），而不是在主机名中；大多数 S3 兼容存储需要这种方式。");
    public static final Setting CHECKPOINT_S3_ACCESS_KEY = define(
            "checkpoint.s3.access-key",
            "pipeforge",
            Setting.Type.STRING,
            "",
            false,
            "The access key; empty to use the AWS default credentials (environment, profile, instance role).",
            "访问密钥；留空时使用 AWS 默认凭据（环境变量、配置文件、实例角色）。");
    public static final Setting CHECKPOINT_S3_SECRET_KEY = define(
            "checkpoint.s3.secret-key",
            "pipeforge",
            Setting.Type.STRING,
            "",
            false,
            "The secret key that goes with the access key.",
            "与访问密钥对应的私有密钥。");
    public static final Setting PLUGIN_DIRS = define(
            "plugins.dirs",
            "pipeforge",
            Setting.Type.LIST,
            "plugins",
            false,
            "The directories with plugin packages, relative to the installation directory. The master plans jobs with them and serves them to the workers.",
            "存放插件包的目录，相对于安装目录。Master 用它们规划作业，并把它们提供给 Worker。");

    // conf/master.yaml
    public static final Setting MASTER_RPC_PORT = define(
            "master.rpc.port",
            "master",
            Setting.Type.INT,
            "6123",
            false,
            "The port of the master's RPC: workers register here, tasks report here, jobs are submitted here.",
            "Master 的 RPC 端口：Worker 在此注册，Task 在此报告，作业在此提交。");
    public static final Setting MASTER_HOST = derive(
            "master.host",
            "master",
            Setting.Type.STRING,
            "the host name of this machine",
            "本机的主机名",
            "The host name or address workers and servers reach this master at; a standby names the leader by it.",
            "Worker 和 Server 访问本 Master 时使用的主机名或地址；备 Master 用它指出主 Master。");
    public static final Setting LEADER_LEASE = define(
            "master.leader.lease",
            "master",
            Setting.Type.DURATION,
            "15s",
            false,
            "How long the leader lease of a master lasts without renewal; with master.metastore.url the masters of a cluster elect their leader through it, and a standby takes over a lease that was not renewed for this long.",
            "主 Master 租约在不续约时的有效时长；设置了 master.metastore.url 时，同一集群的 Master 通过它选主，租约这么久没有续约时由备 Master 接管。");
    public static final Setting MASTER_DIR = define(
            "master.dir",
            "master",
            Setting.Type.STRING,
            "data/master",
            false,
            "The working directory of the master: extracted plugins and the packages it serves to workers.",
            "Master 的工作目录：解压后的插件以及提供给 Worker 的插件包。");
    public static final Setting HEARTBEAT_INTERVAL = define(
            "master.heartbeat.interval",
            "master",
            Setting.Type.DURATION,
            "5s",
            false,
            "How often workers send a heartbeat; the master checks for lost workers as often.",
            "Worker 发送心跳的频率；Master 也按这个频率检查失联的 Worker。");
    public static final Setting HEARTBEAT_TIMEOUT = define(
            "master.heartbeat.timeout",
            "master",
            Setting.Type.DURATION,
            "30s",
            false,
            "After how long without a heartbeat a worker counts as lost and its tasks fail.",
            "多久没有心跳就认为 Worker 失联，它上面的 Task 失败。");
    public static final Setting SCHEDULER_STRATEGY = define(
            "scheduler.strategy",
            "master",
            Setting.Type.STRING,
            "spread",
            false,
            "spread puts the slots of a job on as many workers as possible, pack on as few as possible.",
            "spread 把作业的 Slot 分散到尽量多的 Worker 上，pack 集中到尽量少的 Worker 上。");
    public static final Setting MASTER_METASTORE_URL = define(
            "master.metastore.url",
            "master",
            Setting.Type.STRING,
            null,
            false,
            "The JDBC URL of the metastore the server uses, where the master records checkpoints and the masters elect their leader; required with checkpoint.dir. The server creates the tables, so start a server of this version on it first.",
            "Server 使用的元数据库的 JDBC URL，Master 在其中记录 checkpoint 并选出主 Master；设置了 checkpoint.dir 时必填。表由 Server 创建，因此请先在它上面启动一个本版本的 Server。");
    public static final Setting MASTER_METASTORE_USERNAME = define(
            "master.metastore.username",
            "master",
            Setting.Type.STRING,
            "",
            false,
            "The user of the metastore.",
            "元数据库的用户。");
    public static final Setting MASTER_METASTORE_PASSWORD = define(
            "master.metastore.password",
            "master",
            Setting.Type.STRING,
            "",
            false,
            "The password of the metastore user; best given as PIPEFORGE_MASTER_METASTORE_PASSWORD.",
            "元数据库用户的密码；最好用 PIPEFORGE_MASTER_METASTORE_PASSWORD 提供。");
    public static final Setting MASTER_METASTORE_DRIVER_DIR = define(
            "master.metastore.driver-dir",
            "master",
            Setting.Type.STRING,
            "",
            false,
            "A directory with the JDBC driver of a database whose driver does not ship, such as MySQL Connector/J; relative to the installation directory.",
            "存放未随发行版提供的 JDBC 驱动（例如 MySQL Connector/J）的目录，相对于安装目录。");
    public static final Setting MASTER_METASTORE_POOL_SIZE = define(
            "master.metastore.pool-size",
            "master",
            Setting.Type.INT,
            "4",
            false,
            "The connections the master keeps to the metastore.",
            "Master 与元数据库保持的连接数。");
    public static final Setting SLOT_REQUEST_TIMEOUT = define(
            "scheduler.slot-request-timeout",
            "master",
            Setting.Type.DURATION,
            "5min",
            false,
            "How long a job waits for free slots before it fails with PF-RES-0001.",
            "作业等待空闲 Slot 的最长时间，超过后以 PF-RES-0001 失败。");

    public static final Setting CANCEL_TIMEOUT = define(
            "task.cancel-timeout",
            "master",
            Setting.Type.DURATION,
            "30s",
            false,
            "How long a cancelled task may take to stop before its thread is interrupted; the default of the jobs this master runs.",
            "被取消的 Task 停止前可以使用的时间，超过后中断它的线程；是本 Master 运行的作业的默认值。");

    // conf/worker.yaml
    public static final Setting WORKER_MASTER = define(
            "worker.master.address",
            "worker",
            Setting.Type.ADDRESS,
            "localhost:6123",
            false,
            "Where the worker finds the master: host:port, or a comma-separated list of the masters of a cluster with standbys; the worker follows the leader among them.",
            "Worker 连接 Master 的地址：host:port，有备 Master 时为集群中各 Master 的逗号分隔列表；Worker 会跟随其中的主 Master。");
    public static final Setting WORKER_HOST = derive(
            "worker.host",
            "worker",
            Setting.Type.STRING,
            "the host name of this machine",
            "本机的主机名",
            "The host name or address other processes reach this worker at.",
            "其他进程访问本 Worker 时使用的主机名或地址。");
    public static final Setting WORKER_RPC_PORT = define(
            "worker.rpc.port",
            "worker",
            Setting.Type.INT,
            "6125",
            false,
            "The port the master deploys and cancels tasks on.",
            "Master 部署和取消 Task 使用的端口。");
    public static final Setting WORKER_DATA_PORT = define(
            "worker.data.port",
            "worker",
            Setting.Type.INT,
            "6124",
            false,
            "The port tasks on other workers read the rows of this worker's tasks from.",
            "其他 Worker 上的 Task 读取本 Worker 上 Task 数据的端口。");
    public static final Setting WORKER_RPC_ADVERTISED_PORT = derive(
            "worker.rpc.advertised-port",
            "worker",
            Setting.Type.INT,
            "worker.rpc.port",
            "worker.rpc.port",
            "The port the master reaches worker.rpc.port at when it differs, such as behind NAT, a container port mapping or a proxy.",
            "Master 访问 worker.rpc.port 时使用的端口，在两者不同时设置，例如经过 NAT、容器端口映射或代理时。");
    public static final Setting WORKER_DATA_ADVERTISED_PORT = derive(
            "worker.data.advertised-port",
            "worker",
            Setting.Type.INT,
            "worker.data.port",
            "worker.data.port",
            "The port other workers reach worker.data.port at when it differs, such as behind NAT, a container port mapping or a proxy.",
            "其他 Worker 访问 worker.data.port 时使用的端口，在两者不同时设置，例如经过 NAT、容器端口映射或代理时。");
    public static final Setting WORKER_SLOTS = derive(
            "worker.slots",
            "worker",
            Setting.Type.INT,
            "the number of processors",
            "CPU 核数",
            "How many tasks the worker runs at the same time.",
            "Worker 同时运行的 Task 数量。");
    public static final Setting WORKER_LABELS = define(
            "worker.labels",
            "worker",
            Setting.Type.MAP,
            "",
            false,
            "Key and value pairs jobs can require, such as zone=east or net=db-zone.",
            "作业可以要求的键值对，例如 zone=east 或 net=db-zone。");
    public static final Setting WORKER_RESOURCE_GROUP = define(
            "worker.resource-group",
            "worker",
            Setting.Type.STRING,
            "default",
            false,
            "The resource group the worker belongs to.",
            "Worker 所属的资源组。");
    public static final Setting WORKER_DIR = define(
            "worker.dir",
            "worker",
            Setting.Type.STRING,
            "data/worker",
            false,
            "The working directory of the worker: the plugin packages it downloaded from the master, and the work directories of the running jobs under jobs/.",
            "Worker 的工作目录：从 Master 下载的插件包，以及 jobs/ 下运行中作业的工作目录。");
    public static final Setting WORKER_LOG_DIR = define(
            "worker.log.dir",
            "worker",
            Setting.Type.STRING,
            "logs/tasks",
            false,
            "Where tasks write their own logs, relative to the installation directory: <job>/<run>/<vertex>-<subtask>-<attempt>.log.",
            "Task 写自己日志的目录，相对于安装目录：<job>/<run>/<vertex>-<subtask>-<attempt>.log。");
    public static final Setting WORKER_LOG_MAX_FILE_SIZE = define(
            "worker.log.max-file-size",
            "worker",
            Setting.Type.SIZE,
            "64MB",
            false,
            "The size at which a task log file is rolled; offsets in the log stay the same.",
            "Task 日志文件滚动的大小；日志中的偏移量保持不变。");
    public static final Setting WORKER_LOG_MAX_FILES = define(
            "worker.log.max-files",
            "worker",
            Setting.Type.INT,
            "5",
            false,
            "How many files of one task log are kept, the current one included; older ones are deleted.",
            "每个 Task 日志保留的文件数，包括当前文件；更早的文件会被删除。");
    public static final Setting WORKER_LOG_RETENTION = define(
            "worker.log.retention",
            "worker",
            Setting.Type.DURATION,
            "7d",
            false,
            "How long the task logs of a run are kept after their last write; the worker checks every hour.",
            "一次运行的 Task 日志在最后一次写入后保留多久；Worker 每小时检查一次。");
    public static final Setting WORKER_RETRY = define(
            "worker.registration-retry",
            "worker",
            Setting.Type.DURATION,
            "1s",
            false,
            "How often a worker that is not connected tries to register.",
            "未连接的 Worker 尝试注册的频率。");
    public static final Setting NETWORK_MEMORY = derive(
            "worker.memory.network",
            "worker",
            Setting.Type.SIZE,
            "10% of the maximum heap, at least 64MB and at most 1GB",
            "最大堆的 10%，不少于 64MB、不超过 1GB",
            "The memory for network buffers of the data exchange.",
            "数据交换使用的网络缓冲内存。");
    public static final Setting CANCEL_KILL_TIMEOUT = define(
            "task.cancel-kill-timeout",
            "worker",
            Setting.Type.DURATION,
            "3min",
            false,
            "How long after a cancel a task that ignores cancel and interrupt is given up: it fails with PF-RES-0005 and its thread is reported as left behind.",
            "取消后多久仍不响应取消和中断的 Task 会被放弃：它以 PF-RES-0005 失败，它的线程被报告为残留。");
    public static final Setting TASK_MEMORY = derive(
            "worker.memory.task",
            "worker",
            Setting.Type.SIZE,
            "half of the heap left after the network memory, split over the slots, at least 16MB",
            "扣除网络内存后剩余堆的一半，按 Slot 平分，不少于 16MB",
            "The memory one task may hold in rows waiting for its sink; its reader waits when they reach it.",
            "一个 Task 等待写入 Sink 的行最多占用的内存；达到后它的 Reader 会等待。");
    public static final Setting HEAP_GUARD_ENABLED = define(
            "worker.heap-guard.enabled",
            "worker",
            Setting.Type.BOOLEAN,
            "true",
            false,
            "Whether the heap guard slows down, and at last fails, the run that holds the most memory when the heap of the worker runs full.",
            "Worker 的堆快满时，堆守护是否让占用内存最多的运行减速，并最终让它失败。");
    public static final Setting HEAP_GUARD_PAUSE_PERCENT = define(
            "worker.heap-guard.pause-percent",
            "worker",
            Setting.Type.INT,
            "85",
            false,
            "The heap use, in percent of the maximum heap, at which the sources of the run holding the most memory stop reading until it is lower again.",
            "堆使用达到最大堆的这个百分比时，占用内存最多的运行的 Source 停止读取，直到堆使用重新低于它。");
    public static final Setting HEAP_GUARD_FAIL_PERCENT = define(
            "worker.heap-guard.fail-percent",
            "worker",
            Setting.Type.INT,
            "92",
            false,
            "The heap use, in percent of the maximum heap, that fails the tasks of the run holding the most memory with PF-RES-0002 once it lasted worker.heap-guard.fail-after.",
            "堆使用达到最大堆的这个百分比并持续 worker.heap-guard.fail-after 后，占用内存最多的运行在该 Worker 上的 Task 以 PF-RES-0002 失败。");
    public static final Setting HEAP_GUARD_FAIL_AFTER = define(
            "worker.heap-guard.fail-after",
            "worker",
            Setting.Type.DURATION,
            "10s",
            false,
            "How long the heap must stay at worker.heap-guard.fail-percent before a run fails.",
            "堆使用需要在 worker.heap-guard.fail-percent 以上持续多久，才会让一个运行失败。");
    public static final Setting CLASS_LOADER_LEAK_TIMEOUT = define(
            "worker.class-loader-leak-timeout",
            "worker",
            Setting.Type.DURATION,
            "1min",
            false,
            "How long after a run ended the class loaders of its plugins may take to be collected; one still reachable then, and after a garbage collection, is logged as leaked with what holds it.",
            "运行结束后，其插件的 ClassLoader 最多可以用多久被回收；届时并且在一次垃圾回收之后仍可达的 ClassLoader 会作为泄漏记录到日志中，并给出持有者。");
    public static final Setting DISK_QUOTA_PER_JOB = define(
            "worker.disk.quota-per-job",
            "worker",
            Setting.Type.SIZE,
            "10GB",
            false,
            "What one job may hold on the disk of a worker: the work directories of its readers and writers under worker.dir and its task logs. A job over it has its tasks on the worker fail with PF-RES-0004.",
            "一个作业在一个 Worker 的磁盘上最多可以占用的空间：worker.dir 下它的 Reader 和 Writer 的工作目录以及它的 Task 日志。超过时，它在该 Worker 上的 Task 以 PF-RES-0004 失败。");
    public static final Setting BUFFER_SIZE = define(
            "network.buffer-size",
            "worker",
            Setting.Type.SIZE,
            "32KB",
            false,
            "The size of a network buffer.",
            "网络缓冲的大小。");
    public static final Setting BUFFERS_PER_CHANNEL = define(
            "network.buffers-per-channel",
            "worker",
            Setting.Type.INT,
            "2",
            false,
            "The buffers each input channel owns.",
            "每个输入通道的专属缓冲数。");
    public static final Setting FLOATING_BUFFERS = define(
            "network.floating-buffers-per-gate",
            "worker",
            Setting.Type.INT,
            "8",
            false,
            "The buffers an input shares among its channels when producers report a backlog.",
            "生产者报告积压时，一个输入在各通道之间共享的缓冲数。");
    public static final Setting BUFFER_TIMEOUT = define(
            "network.buffer-timeout",
            "worker",
            Setting.Type.DURATION,
            "100ms",
            false,
            "After how long a buffer that is not full is sent anyway.",
            "未满的缓冲在多久之后也会被发送。");
    public static final Setting MAX_ROW_BYTES = define(
            "task.max-row-bytes",
            "worker",
            Setting.Type.SIZE,
            "64MB",
            false,
            "The largest row a task takes, estimated in memory, and the largest it exchanges with another task; a larger row fails its job with PF-DATA-0007.",
            "Task 接收的单行大小上限（按内存估算），也是 Task 之间交换的单行大小上限；更大的行会让它的作业以 PF-DATA-0007 失败。");
    public static final Setting LOB_INLINE_THRESHOLD = define(
            "lob.inline-threshold",
            "worker",
            Setting.Type.SIZE,
            "1MB",
            false,
            "The largest text or binary value a reader of a lob: streaming plugin keeps in memory; a larger one is spilled to the task's work directory and passed on as a reference.",
            "lob: streaming 插件的 Reader 在内存中保留的最大文本或二进制值；更大的值溢写到 Task 的工作目录，以引用的方式传递。");
    public static final Setting LOB_MAX_BYTES = define(
            "lob.max-bytes",
            "worker",
            Setting.Type.SIZE,
            "1GB",
            false,
            "The largest text or binary value a reader may read; a larger one is a bad row (PF-DATA-0007).",
            "Reader 可以读取的最大文本或二进制值；更大的值按坏行处理（PF-DATA-0007）。");

    private Settings() {}

    private static Setting define(
            String key,
            String file,
            Setting.Type type,
            @Nullable String value,
            boolean required,
            String en,
            String zh) {
        return add(new Setting(key, file, type, value, null, required, Map.of("en-US", en, "zh-CN", zh)));
    }

    private static Setting derive(
            String key, String file, Setting.Type type, String derivedEn, String derivedZh, String en, String zh) {
        return add(new Setting(
                key,
                file,
                type,
                null,
                Map.of("en-US", derivedEn, "zh-CN", derivedZh),
                false,
                Map.of("en-US", en, "zh-CN", zh)));
    }

    private static Setting add(Setting setting) {
        if (ALL.putIfAbsent(setting.key(), setting) != null) {
            throw new IllegalStateException("setting " + setting.key() + " is defined twice");
        }
        return setting;
    }

    /** Every setting, in the order of the reference. */
    public static List<Setting> all() {
        return Collections.unmodifiableList(new ArrayList<>(ALL.values()));
    }

    public static Optional<Setting> find(String key) {
        return Optional.ofNullable(ALL.get(key));
    }
}
