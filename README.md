<img src="docs/assets/demo.gif" alt="scripts/demo.sh ���ն������������顢ע�ᡢ�������������� 302��404��410����� 429��ͳ���� AI ����" width="100%">

<sub>`scripts/demo.sh` ����ʵ������������ �� ע�� �� ���� �� 302 �� 404 �� 410 �� ��� 429 �� ͳ�� �� AI ����</sub>

# SmartLink

�������񡣽��ճ� URL �����ض��룬���ʶ��뷵�� `302` ����¼һ�η��ʣ��ṩ����ͳ�ơ�MCP ֻ�����ߺͻ��ڷ����ͳ����ʵ�� AI ���档

## Requirements

- JDK 21
- Docker �� Docker Compose
- 4 GB �����ڴ棨Ӧ�á�PostgreSQL��Redis��Kafka ͬʱ���У�

## Getting started

```bash
./mvnw -B -DskipTests package
docker compose -f docker-compose.yml -f docker-compose.local.yml up -d
bash scripts/seed.sh
bash scripts/demo.sh
```

`seed.sh` ����һ���� 60 �η��ʵ��������ӡ�`demo.sh` �������󽡿���顢ע�ᡢ��������ת��ȱʧ���롢�������ӡ���ͳ�ƺ� AI ���档�ű������ظ����У�ÿ��ʹ���µ��û��������Ϳͻ��� IP���� 7 ����ȵ���һ���������ٴ��������`SKIP_QUOTA_WAIT=1` �������ȴ���

�������ṩ������ڣ�

| ��ַ | ���� |
| --- | --- |
| `http://localhost:8080/` | ��ʾҳ��ע�ᡢ�������ӡ���ת���鿴ͳ�� |
| `http://localhost:8080/swagger-ui/index.html` | OpenAPI �ĵ� |
| `http://localhost:8080/actuator/prometheus` | Prometheus ָ�� |

## Architecture

```mermaid
flowchart TD
    A["GET /abc123"] --> B["RedirectController"]
    B --> C["UrlResolver<br/>��ʽУ�� �� ��¡������ �� ����"]
    C -->|δ����| D["Redisson per-code ��<br/>�����ٴζ�����"]
    D --> E[("PostgreSQL")]
    D --> F[("Redis")]
    C -->|����| G["302 Location"]
    E --> G
    B -.�첽.-> H["�н����"]
    H --> I[("Kafka")]
    I --> J["ClickEventConsumer"]
    J --> E
```

����·���ڷ��� `302` ֮ǰ�����������¼�д������ڶ��к��ɺ�̨�̷߳��͵� Kafka��ͳ��д����ӳٲ�Ӱ����ת��Ӧʱ�䡣

## Cache

��ȡ˳��Ϊ�����ʽУ�顢��¡��������Redis��per-code ����PostgreSQL������δ����ʱ�� Redisson �������ĸ������Դ��ȡ�������ٴμ�黺�棻δȡ����������ֱ�Ӷ����ݿ⣬�Ҳ�����档ɾ������ʹ��ͬһ�� per-code ���������ݿ������뻺��ʧЧ��

Redis ������ʱ����Դ��ȡ��ÿ��Ԥ�����ƣ�Ԥ��ľ����� `503`�����⻺�����ת��Ϊ���ݿ���ϡ�

| ���� | Ĭ��ֵ | ˵�� |
| --- | --- | --- |
| `app.cache.lock-wait` | `500ms` | ����ȴ�����ʱ�䣬��ʱ�󽵼�ֱ�� |
| `app.cache.lock-lease` | `2s` | ����Լ�������˳�������Լ�ͷ� |
| `app.cache.mutation-lock-wait` | `2s` | ɾ���ȴ�����ʱ�䣬��ʱ���ش��� |
| `app.cache.db-fallback-budget-per-second` | `300` | Redis ������ʱ��ÿ���Դ���� |
| `app.bloom.expected-insertions` | `200000` | ��¡���������� |
| `app.bloom.false-positive-rate` | `0.01` | �����ʣ�����ʱ��һ�����ݿ��ѯ |

## Rate limiting

| ��λ | ��� |
| --- | --- |
| �������� | 5 / ���� / IP |
| �ѵ�¼���� | 30 / ���� / �û� |
| ��ת | 100 / ���� / IP |
| ��¼ | 5 / 15 ���� / IP |

��ת��������ʵ�֣��� `app.rate-limit.redirect-strategy` ѡ��

- `bucket4j`������Ͱ��ƽ��ͻ����Ĭ��ֵ��
- `fixed-window`��Redis ���� Lua �ű���ɼ�������ڣ�һ���������������ڱ߽�����ͻ����

�������̶�ʹ�� Lua �̶����ڣ���֤�����ͬһ������ԭ�ӡ�

## Click events

��ת�ɹ���д��������н���У���̨�̰߳������͡�������ʱ�����¼����ۼӶ�����������ת�Է��� `302`��

���Ѷ˰���д�����ݿ⣺`INSERT ... ON CONFLICT (event_id) DO NOTHING` �����ظ�Ͷ�ݣ�`urls.click_count` ������ʵ�ʲ���������ۼӣ�������ͬһ�����ڣ������ύ����ύλ�㡣������ϢΥ��Լ��ʱ���������������⣬ͬ��������Ϣ����д�롣

| ���� | Ĭ��ֵ | ˵�� |
| --- | --- | --- |
| `app.event.topic` | `smartlink.url-clicks.v1` | �¼����⣬��������Ϊ `topic + ".DLT"` |
| `app.event.queue-capacity` | `20000` | �����ڶ��г��� |
| `app.event.send-batch-size` | `200` | ���η������� |

## AI reports

`POST /api/ai/analysis` ���ؽṹ�����档������ȼ��㴰��ͳ�����쳣����������� `facts` �� `evidence`���� `E1`��`E2` �ȱ�ʶ����ģ��ֻ����������֤�ݱ�ʶ��������������á�����ǰУ��ṹ��`summary` �ǿա�ÿ�� `finding` ��������һ����ʶ���������ñ����ɷ���˲�����У��ʧ��ʱ `status` Ϊ `INVALID_MODEL_OUTPUT`������������`facts` �� `evidence` ������

ģ�͵��������ڶ����̣߳���ʱ��ȡ�������� `MODEL_TIMEOUT`���������ź������ƣ�����ʱ���� `MODEL_UNAVAILABLE`�����ߵ���ͨ�� `ToolCallingManager` ��������� 4 �֡�

## MCP server

`/mcp` ��¶����ֻ�����ߣ�`get_short_link`��`get_traffic_stats`��`detect_traffic_anomaly`���ͻ���ʹ���� REST ��ͬ�� JWT�������������󷵻� `403`��

## Configuration

| �������� | ˵�� |
| --- | --- |
| `DB_NAME` / `DB_USERNAME` / `DB_PASSWORD` | PostgreSQL ������Ϣ |
| `JWT_SECRET` | ����ǩ����Կ������ 32 �ֽ� |
| `IP_HASH_PEPPER` | �ͻ��� IP ��ϣ���� |
| `APP_BASE_URL` | ƴ�Ӷ���ʱʹ�õĶ����ַ |
| `REDIRECT_STRATEGY` | `bucket4j` �� `fixed-window` |
| `EVENT_TOPIC` | �¼����� |
| `OTLP_TRACES_ENDPOINT` | OTLP ���նˣ�Ĭ��ָ�� Compose �ڵ� Jaeger |
| `AI_PROVIDER` | `none` ʱʹ�����߽ű�ģ�ͣ��������ⲿ���� |
| `DEEPSEEK_API_KEY` | ���� `AI_PROVIDER=deepseek` ʱ��Ҫ |

## Benchmarks

��̨��������ͬ VPC ˽�����磨ping 0.32 ms����JMeter ���ݼ�ѹ��ÿ�� 60 �룬��ת���������ɲ�����λ��������Ʊ��ֿ�������ѹ�������� 6.5�C6.7k req/s ���ͣ�ͼ�и�λΪѹ���������ƣ������������������

| ���� | P99 |
| :---: | :---: |
| ![����](docs/assets/chart-throughput.svg) | ![P99](docs/assets/chart-p99.svg) |

400 ������λ����������ʵ�ֵĶ��գ�

| ʵ�� | ���� | P50 | P99 |
| --- | --- | --- | --- |
| `bucket4j`������Ͱ��CAS�� | 392 req/s | 852 ms | 2,998 ms |
| `fixed-window`��Lua�� | 5,734 req/s | 65 ms | 123 ms |

����Ͱ�ڸ߲����������½���ԭ���� Bucket4j �� Lettuce ����ʹ�� compare-and-swap�����������дͬһ�� per-IP Ͱ����ͻ�����ԡ�150 ����ʱ���߳�ת����ʾ 202 �������߳����� 197 ��ͣ�� `LettuceBasedProxyManager.getFutureValue`��Redis `MONITOR` ��¼ÿ����תԼ 19.7 ���������ԭ�� Lua �󣬸õ�λ�������� 14.6 ����

Ӧ����������Ϊ 2 ��ʱ�������� 2,136 req/s ���ͣ�P50 �� 9 ms ���� 194 ms��P99 �� 83 ms ���� 291 ms��

����������Ķ��գ�

| ����ǰ / �� |
| :---: |
| ![����](docs/assets/chart-cache.svg) |

| ���� | ���� | �������� |
| --- | --- | --- |
| ȱʧ���룬10 ���� 30 �� | 88,916 �����ݿ��ѯ | 0 |
| �ȵ���ͻ����30 ���� 2 �� | 15 �λ�Դ���ִβ��� 132.7%�� | 1 �Σ����� 0%�� |

ʵ�����á��������ܺ͸��ַ����� [�ƶ���������](docs/capacity-cloud.md) �� [������ձ���](benchmarks/RESULTS.md)��

## Testing

```bash
./mvnw -B verify
```

112 �����ԣ�20 �������࣬���� 11 ��ʹ�� Testcontainers ������ʵ PostgreSQL��Redis �� Kafka�����ǻ���һ���ԣ���ɾ�����������������������ԭ���ԡ��̶����ڵĴ��ڹ������ʵ����������ʵ Broker ���ظ�Ͷ�������Ÿ��롢AI ���У�������ʧ�ܡ�

## Project layout

```
src/main/java/io/github/simmonsep/smartlink/
  ai/           ģ�����ء����ߡ�������Լ
  bloom/        ��¡������
  cache/        ��ԴԤ�㡢per-code ��
  config/       ��ȫ��Redis��Kafka����������
  controller/   ��ת��������ͳ�ơ���Ȩ
  event/        ���С������ߡ�Kafka ����
  mcp/          MCP ����
  ratelimit/    ������������Ͱ���̶�����
  service/      ҵ����š������ȡ������ͳ��
docs/
  assets/       README ��ʾ��ͼ��
  evidence/     �ؼ�����ʵ�顢���˺͹۲��¼
benchmarks/     ѹ�⸺�ء�ʵ�鱨����ؼ�����
```

## Documentation

| �ĵ� | ���� |
| --- | --- |
| [docs/architecture.md](docs/architecture.md) | ģ���ϵ�����ݿھ������ϱ߽硢���ȡ�� |
| [docs/capacity-cloud.md](docs/capacity-cloud.md) | ����ʵ��Ļ�������λ�������������� |
| [docs/demo.md](docs/demo.md) | �������ĸ��ֲ�������� |
| [benchmarks/RESULTS.md](benchmarks/RESULTS.md) | �������������գ�ÿ���� 3 �� |
| [docs/evidence/](docs/evidence/) | ����ʵ�顢���ˡ�ִ�мƻ���JFR��trace |

������������ JMeter HTML ������ѹ��ű����ɡ��ֿ��ṩ�ɸ��ܵĸ��ء��������ܡ��ؼ�����˲����Ͷ��˼�¼��

## License

MIT���� [LICENSE](LICENSE)��
