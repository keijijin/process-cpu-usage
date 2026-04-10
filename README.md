# process_cpu_usage 検証サンプル

`process_cpu_usage` が「JVM プロセス単体の CPU 使用率」であり、Pod 全体の監視指標には向かないことを確かめるための最小サンプルです。

このサンプルで確認できること:

- `process_cpu_usage` は Micrometer が `OperatingSystemMXBean#getProcessCpuLoad()` 由来の値として公開する
- 値は JVM プロセスの CPU 使用率であり、同じ Pod のサイドカー負荷は含まれない
- CPU limit を小さくして JVM 側で CPU を燃やすと、`container_cpu_cfs_throttled_seconds_total` は増えるが、`process_cpu_usage` だけではスロットリング発生の有無は分からない
- CPU Request は `process_cpu_usage` に反映されないため、HPA の CPU 利用率とスケール感が一致しないことがある

## 構成

- Spring Boot + Actuator + Micrometer Prometheus
- `POST /load/jvm/start?threads=N`: JVM 内で CPU を燃やす
- `POST /load/jvm/stop`: CPU 負荷を止める
- `GET /diagnostics`: JVM が見ている CPU 情報を JSON で返す
- `GET /actuator/prometheus`: `process_cpu_usage` などを確認する
- `k8s/demo.yaml`: 低い CPU request/limit を持つアプリコンテナ + 常時 CPU を消費するサイドカー

## ローカル起動

```bash
mvn spring-boot:run
```

別端末で確認:

```bash
curl -s localhost:8080/diagnostics | jq
curl -s localhost:8080/actuator/prometheus | rg "process_cpu_usage|system_cpu_usage"
```

JVM 内で CPU を燃やす:

```bash
curl -X POST "http://localhost:8080/load/jvm/start?threads=4"
watch -n 2 'curl -s localhost:8080/diagnostics ; echo ; curl -s localhost:8080/actuator/prometheus | rg "process_cpu_usage"'
```

止める:

```bash
curl -X POST http://localhost:8080/load/jvm/stop
```

期待される観察:

- `/diagnostics` の `processCpuLoadRaw` と Prometheus の `process_cpu_usage` が近い値になる
- `threads` を増やすと `process_cpu_usage` が上がる
- これは JVM プロセスだけの値であり、Pod やコンテナ全体の使用量とは同義ではない

## Kubernetes / OpenShift での確認

### 1. イメージをビルド

```bash
docker build -t process-cpu-usage-demo:local .
```

### 2. クラスタへ配備

```bash
kubectl apply -f k8s/demo.yaml
kubectl -n process-cpu-usage-demo port-forward svc/process-cpu-usage-demo 8080:8080
```

OpenShift なら `kubectl` を `oc` に置き換えて構いません。

OpenShift で `process_cpu_usage` を Monitoring から引きたい場合は、namespace を cluster monitoring 対象にし、`ServiceMonitor` を作成します。このリポジトリでは `k8s/openshift.yaml` にその設定を含めています。

```bash
oc new-project process-cpu-usage-demo
sed "s/PLACEHOLDER_NAMESPACE/process-cpu-usage-demo/g" k8s/openshift.yaml | oc apply -f -
oc start-build process-cpu-usage-demo --from-dir=. --follow
```

もしクラスタの binary build が使えない場合は、アプリイメージを外部でビルドして push するか、検証用にソース配置型の Deployment へ切り替えても構いません。

### 3. JVM 側の CPU を上げる

```bash
curl -X POST "http://localhost:8080/load/jvm/start?threads=4"
```

### 4. Prometheus / OpenShift Monitoring で比較する

`process_cpu_usage`:

```promql
process_cpu_usage{job="process-cpu-usage-demo", namespace="process-cpu-usage-demo"}
```

アプリコンテナ単体の CPU 使用量:

```promql
rate(container_cpu_usage_seconds_total{namespace="process-cpu-usage-demo", pod=~"process-cpu-usage-demo-.*", container="app", cpu="total"}[2m])
```

サイドカー単体の CPU 使用量:

```promql
rate(container_cpu_usage_seconds_total{namespace="process-cpu-usage-demo", pod=~"process-cpu-usage-demo-.*", container="sidecar-burner", cpu="total"}[2m])
```

Pod 全体の CPU 使用量:

```promql
sum by (pod) (
  rate(container_cpu_usage_seconds_total{namespace="process-cpu-usage-demo", pod=~"process-cpu-usage-demo-.*", container!="" , cpu="total"}[2m])
)
```

CPU スロットリング:

```promql
sum by (container) (
  rate(container_cpu_cfs_throttled_seconds_total{namespace="process-cpu-usage-demo", pod=~"process-cpu-usage-demo-.*", container!=""}[2m])
)
```

ターゲット疎通確認:

```promql
up{job="process-cpu-usage-demo", namespace="process-cpu-usage-demo"}
```

HPA と比較する場合は、以下の HPA を使います。

```yaml
apiVersion: autoscaling/v2
kind: HorizontalPodAutoscaler
metadata:
  name: process-cpu-usage-demo
spec:
  scaleTargetRef:
    apiVersion: apps/v1
    kind: Deployment
    name: process-cpu-usage-demo
  minReplicas: 1
  maxReplicas: 3
  metrics:
    - type: Resource
      resource:
        name: cpu
        target:
          type: Utilization
          averageUtilization: 80
```

### 5. OpenShift 上で実際に確認できたこと

この環境では、`/load/jvm/start?threads=4` 実行後に以下を確認できました。

- `/diagnostics` の `availableProcessors` は `1`
- `/diagnostics` の `processCpuLoadRaw` は `0.998...`
- OpenShift Monitoring の `process_cpu_usage{job="process-cpu-usage-demo", namespace="process-cpu-usage-demo"}` は `0.995...`
- OpenShift Monitoring の `rate(container_cpu_usage_seconds_total{namespace="process-cpu-usage-demo", pod="process-cpu-usage-demo-5bcff9dffc-8jsd5", container="app", cpu="total"}[2m])` は `0.195...`
- OpenShift Monitoring の `rate(container_cpu_cfs_throttled_seconds_total{namespace="process-cpu-usage-demo", pod="process-cpu-usage-demo-5bcff9dffc-8jsd5", container="app"}[2m])` は `1.355...`
- OpenShift Monitoring の `increase(container_cpu_usage_seconds_total{namespace="process-cpu-usage-demo", pod="process-cpu-usage-demo-5bcff9dffc-8jsd5", container="sidecar-burner", cpu="total"}[2m])` は `59.868...` で、`app` の `23.388...` より大きい

つまり、CPU 制限下で JVM が認識している CPU 数を分母にした `process_cpu_usage` が、OpenShift Monitoring 経由でも取得できることが確認できました。

また、この環境では `process_cpu_usage` がほぼ `1.0` でも、アプリコンテナの `container_cpu_usage_seconds_total` の rate は `0.195...` に留まり、同じ Pod の sidecar がより大きい CPU 増分を示しました。これは `process_cpu_usage` が Pod 全体ではなく JVM プロセスだけを見ている、という説明と整合します。

さらに HPA を `averageUtilization: 80` で作成すると、CPU request が `app=100m` と `sidecar-burner=100m` の合計 `200m` を分母にして判定されるため、`process_cpu_usage` と HPA の CPU 利用率は一致しません。sidecar が常時 CPU を使っているので、アプリ JVM がほぼ idle でも HPA は高い CPU 利用率を観測してスケールできます。

実際に idle 時点でも次を確認できました。

- `/diagnostics` の `processCpuUsagePercent` は `1.16`
- metrics API の Pod 使用量は `app ~= 4m`, `sidecar-burner ~= 499m`
- HPA は `cpu: 414%/80%` を観測して `replicas=3` までスケール

これは、HPA が Pod 全体の CPU 使用量を request 合計で評価する一方、`process_cpu_usage` は JVM プロセス単体だけを見ているためです。

途中で `container_cpu_usage_seconds_total` と `container_cpu_cfs_throttled_seconds_total` が空になる事象もありましたが、原因はアプリではなく cluster monitoring 側の kubelet / cAdvisor 到達性でした。この環境では `kubernetes.io/kubelet-serving` CSR を承認した後に回復し、最終的に `metrics-server` と `v1beta1.metrics.k8s.io` も正常化しました。

### 6. 期待される見え方

1. サイドカーが常時 CPU を消費していても、`process_cpu_usage` はアプリ JVM の値しか増えません。
2. Pod 全体の CPU は `app + sidecar-burner` の合計になるため、`process_cpu_usage` より大きく見えることがあります。
3. `app` コンテナの CPU limit は `500m` なので、JVM 負荷を上げると `container_cpu_cfs_throttled_seconds_total` が増えやすくなります。
4. それでも `process_cpu_usage` は「どれだけ throttled されたか」を直接は示しません。
5. `app` の CPU request は `100m` ですが、`process_cpu_usage` は request を分母にしないため、HPA の CPU 利用率と 1:1 には対応しません。

## このサンプルでの読み方

- `process_cpu_usage`: JVM 内部の負荷を見る補助指標
- `container_cpu_usage_seconds_total`: Pod / コンテナ全体の実使用量を見る主指標
- `container_cpu_cfs_throttled_seconds_total`: CPU 制限による詰まりを見る主指標

つまり、OpenShift で Pod の CPU リソースを監視するなら、主に見るべきなのはコンテナ系メトリクスであり、`process_cpu_usage` は JVM 内部分析用に使う、という整理をこのサンプルで確認できます。
