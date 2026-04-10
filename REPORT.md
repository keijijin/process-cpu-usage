# `process_cpu_usage` 検証レポート

## 1. 目的

以下の説明が、今回作成したサンプル実装と OpenShift 上の実測データに照らして妥当かを確認した。

> `process_cpu_usage` は、Micrometer が `OperatingSystemMXBean#getProcessCpuLoad()` を用いて取得する、JVMプロセス単体のCPU使用率です。  
> 分母は JVM が認識するCPU数であり、Java 10以降では cgroup を認識するため、CPU limit が設定されている場合はおおむね limit を100%としたスケール感の値になります。  
> ただし、以下の理由から Pod全体のリソース監視には適していません。  
> スロットリングを検知できません  
> CPU制限（CFS throttling）が発生していても把握できません  
> サイドカーの負荷が含まれません  
> Pod全体のCPU使用量を過小評価する可能性があります  
> CPU Requestを考慮しません  
> オートスケール（HPA）との整合が取れない場合があります  
> そのため、OpenShiftでは `container_cpu_usage_seconds_total`（rateで算出）や `container_cpu_cfs_throttled_seconds_total` を主指標として使用し、`process_cpu_usage` は JVM内部の負荷分析（GCなど）用の補助指標として扱うことを推奨します。

## 2. 検証環境

- Spring Boot + Actuator + Micrometer Prometheus
- `GET /diagnostics` で JVM が見ている CPU 情報を返却
- `POST /load/jvm/start?threads=N` で JVM 内に CPU 負荷を生成
- Pod は 2 コンテナ構成
- `app`: Java アプリ本体
- `sidecar-burner`: 常時 CPU を消費する BusyBox sidecar
- `app` の resources:
- `requests.cpu = 100m`
- `limits.cpu = 500m`
- `sidecar-burner` の resources:
- `requests.cpu = 100m`
- `limits.cpu = 500m`
- HPA:
- `averageUtilization = 80`
- `minReplicas = 1`
- `maxReplicas = 3`

## 3. 確認方法

確認には以下を使用した。

- JVM 観測値: `GET /diagnostics`
- Micrometer/Prometheus 指標: `process_cpu_usage`
- Pod/コンテナ CPU: `container_cpu_usage_seconds_total`
- スロットリング: `container_cpu_cfs_throttled_seconds_total`
- HPA 判定値: `metrics.k8s.io` API および `oc describe hpa`

主に確認したクエリ:

```promql
process_cpu_usage{job="process-cpu-usage-demo", namespace="process-cpu-usage-demo"}
```

```promql
rate(container_cpu_usage_seconds_total{namespace="process-cpu-usage-demo", pod=~"process-cpu-usage-demo-.*", container="app", cpu="total"}[2m])
```

```promql
rate(container_cpu_cfs_throttled_seconds_total{namespace="process-cpu-usage-demo", pod=~"process-cpu-usage-demo-.*", container="app"}[2m])
```

## 4. 実測結果

### 4.0 3 視点比較表

同じ「CPU」を見ていても、`process_cpu_usage`、コンテナ系メトリクス、HPA が見ている対象と単位は異なる。以下では「JVM視点」「コンテナ視点」「Pod/HPA視点」の 3 列で比較する。

| 項目 | JVM視点 | コンテナ視点 | Pod/HPA視点 |
| --- | --- | --- | --- |
| 主に使う指標 | `process_cpu_usage` | `rate(container_cpu_usage_seconds_total)` と `rate(container_cpu_cfs_throttled_seconds_total)` | `metrics.k8s.io` の Pod 使用量、HPA の `currentMetrics` |
| 何を見ているか | JVM プロセス単体の最近の CPU 使用率 | 各コンテナが実際に消費した CPU と、制限で止められた度合い | Pod 全体の CPU 使用量と、それを request 合計で見た利用率 |
| 単位 / スケール | `0.0 - 1.0` の割合 | CPU core 数、または throttled 秒/秒 | CPU 利用率 `% of request`、または Pod 全体の CPU 使用量 |
| `JVM idle + sidecar 高負荷` 時の実測 | `process_cpu_usage ~= 0.0116` (`1.16%`) | `app ~= 4m - 6m`、`sidecar ~= 499m - 500m`、throttling はほぼ `0` に近い | HPA は `cpu: 414% / 80%`、`replicas = 3` |
| `JVM 高負荷` 時の実測 | `process_cpu_usage ~= 0.995` | `app ~= 0.195 core`、`rate(container_cpu_cfs_throttled_seconds_total{container="app"}[2m]) ~= 1.355` | Pod 全体は `app + sidecar` で約 `0.694 core` 相当 |
| 分かること | JVM 自体がどれだけ忙しいか | app / sidecar のどちらが CPU を使っているか、throttling が起きているか | Pod 全体としてどれだけ CPU を使い、HPA がどう判断するか |
| 分からないこと | sidecar の負荷、Pod 全体の使用量、throttling の有無、request 基準の利用率 | JVM 内部の処理要因そのもの | JVM 内部の負荷要因、どのスレッドや GC が原因か |
| この用途に向くか | JVM 内部分析の補助指標として有効 | Pod / コンテナ CPU 監視の主指標として有効 | スケーリング判断や request 基準の運用判断に有効 |

この比較から分かるポイントは次の 3 点である。

- `process_cpu_usage` は JVM の割合指標だが、`container_cpu_usage_seconds_total` の `rate()` は CPU core 数であり、そもそも単位が違う
- `container_cpu_cfs_throttled_seconds_total` は CPU 利用率ではなく、CPU 制限で止められた度合いを表す
- HPA は Pod 全体を request 基準で評価するため、`process_cpu_usage` と一致しない

### 4.1 JVM 負荷を上げた場合

`POST /load/jvm/start?threads=4` 実行後、以下を観測した。

- `/diagnostics.availableProcessors = 1`
- `/diagnostics.processCpuLoadRaw = 0.998...`
- `/diagnostics.processCpuUsagePercent = 99.84`
- `process_cpu_usage{job="process-cpu-usage-demo", namespace="process-cpu-usage-demo"} = 0.995...`
- `rate(container_cpu_usage_seconds_total{..., container="app", cpu="total"}[2m]) = 0.195...`
- `rate(container_cpu_cfs_throttled_seconds_total{..., container="app"}[2m]) = 1.355...`

観察できたこと:

- JVM から見た CPU 数は `1` だった
- JVM 負荷を上げると `process_cpu_usage` はほぼ `1.0` まで上昇した
- 同時に `container_cpu_cfs_throttled_seconds_total` の rate も上がり、スロットリング発生が確認できた
- ただし、スロットリングの有無そのものは `process_cpu_usage` からは直接読み取れなかった

### 4.2 sidecar の影響

同じ Pod で sidecar を常時動作させたまま観測した。

- `increase(container_cpu_usage_seconds_total{..., container="app", cpu="total"}[2m]) = 23.388...`
- `increase(container_cpu_usage_seconds_total{..., container="sidecar-burner", cpu="total"}[2m]) = 59.868...`

観察できたこと:

- sidecar の CPU 増分は app より大きかった
- それでも `process_cpu_usage` は app JVM の観測値だけを表していた
- したがって `process_cpu_usage` は Pod 全体の CPU 使用量を表していない

### 4.3 HPA との不一致

JVM 側を idle のままにして HPA の挙動を確認した。

- `/diagnostics.processCpuUsagePercent = 1.16`
- metrics API 上の Pod 使用量:
- `app ~= 4m`
- `sidecar-burner ~= 499m`
- HPA 判定:
- `cpu: 414% / 80%`
- `replicas = 3`

観察できたこと:

- JVM はほぼ idle なのに、HPA は高 CPU 使用率と判断してスケールした
- 理由は、HPA が Pod 全体の CPU 使用量を request 合計で評価するため
- 今回の Pod では request 合計が `200m` で、sidecar だけで約 `500m` を消費していたため、HPA の利用率は非常に高くなった
- `process_cpu_usage` は request を分母にしないため、HPA の CPU 利用率とは一致しなかった

## 5. 各主張の確認結果

### 5.1 `process_cpu_usage` は JVM プロセス単体の CPU 使用率

確認結果: 妥当

根拠:

- サンプル実装では `/diagnostics` で `OperatingSystemMXBean#getProcessCpuLoad()` と同じ系統の値を表示
- その値と `process_cpu_usage` が近い値を示した
- sidecar が大きく CPU を使っていても、`process_cpu_usage` は sidecar 分を反映しなかった

### 5.2 分母は JVM が認識する CPU 数

確認結果: 妥当

根拠:

- OpenShift 上の `/diagnostics.availableProcessors = 1`
- 同時に `process_cpu_usage` は高負荷時に `0.995...` まで上昇
- これは、JVM が認識した CPU 数を基準に `100%` 近くを表していると解釈できる

### 5.3 スロットリングは `process_cpu_usage` だけでは分からない

確認結果: 妥当

根拠:

- JVM 高負荷時に `process_cpu_usage ~= 0.995`
- 同時に `rate(container_cpu_cfs_throttled_seconds_total{..., container="app"}[2m]) = 1.355...`
- つまり throttling は別メトリクスでは確認できたが、`process_cpu_usage` 単体ではそれが判別できない

### 5.4 sidecar の負荷は `process_cpu_usage` に含まれない

確認結果: 妥当

根拠:

- sidecar の CPU 増分は app より大きかった
- idle 状態でも sidecar は約 `499m` を使用
- それでも `process_cpu_usage` は約 `1%` しか示さず、Pod 全体の負荷を反映しなかった

### 5.5 CPU Request を考慮しないため HPA と整合しない

確認結果: 妥当

根拠:

- `process_cpu_usage` は idle 時に `1.16%`
- 一方 HPA は `cpu: 414%/80%` と判定し `3` replica までスケール
- HPA は Pod 全体の使用量を request 合計で割って評価するが、`process_cpu_usage` は JVM 単体の最近の CPU 使用率であり、評価軸が異なる

## 6. 結論

提示された説明は、今回のサンプル実装と OpenShift 上の実測結果から見て妥当と判断できる。

特に以下は明確に確認できた。

- `process_cpu_usage` は JVM 単体の CPU 使用率である
- CPU limit 配下では、JVM が認識する CPU 数を基準に `100%` に近い値を取りうる
- `process_cpu_usage` だけでは throttling は把握できない
- sidecar の負荷は含まれない
- CPU request を基準に動く HPA とは整合しない

したがって、OpenShift で Pod 全体の CPU リソース監視を行う主指標としては、以下を用いるのが妥当である。

- `container_cpu_usage_seconds_total` を `rate()` で評価する
- `container_cpu_cfs_throttled_seconds_total` を併用して throttling を確認する

`process_cpu_usage` は、JVM 内部の挙動や GC を含むアプリ内部負荷の補助観測に使うのが適切である。
