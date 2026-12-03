# SmartLink ��ʾ�븴��

�ڲֿ��Ŀ¼ִ�С�������Ҫ JDK 21 �� Docker Compose������������������� `docs/evidence/`��

## 0. ����

```bash
./mvnw -B -DskipTests package
docker compose -f docker-compose.yml -f docker-compose.local.yml up -d --build
docker compose ps                      # �ĸ����� healthy
curl -s localhost:8080/actuator/health
```

## 0.5 ����ʾ̨��һ�飨�Ƽ���

������� **http://localhost:8080/**��

1. ���������� �� �㡸ע�Ტ��¼�������ƴ��� localStorage��
2. Ŀ���ַ�� `https://example.com/hello`���������� �� �㡸������
3. �㡸���±�ǩ�򿪡��� �������ַ����Ŀ��վ�㣬�������ʵ 302
4. �ص�ҳ��㡸ͳ�ơ��� �����ۼƵ����24h ���� PV����Сʱ��ʱ��Ͱ����Դ�ֲ�
5. ���㡸�򿪡����� 100 ��/���� �� ҳ����־����� **429**��������������Ч
6. �㡸ɾ������ �ٷ��ʸö��뷵�� **404**�������ѹ��ڵĶ��뷵�� **410**��

ҳ���·�����־��������ӡ��������Ӧ�룬���Զ��� `docs/architecture.md` ��3 �Ŀھ�����ÿ�����֡�

## 1. ��������ת

```bash
BASE=http://localhost:8080
TOKEN=$(curl -s -X POST $BASE/api/v1/auth/register -H 'Content-Type: application/json' \
  -d '{"email":"demo@example.com","password":"password123"}' | sed -n 's/.*"accessToken":"\([^"]*\)".*/\1/p')

curl -s -X POST $BASE/api/v1/urls -H 'Content-Type: application/json' -H "Authorization: Bearer $TOKEN" \
  -d '{"longUrl":"https://example.com/demo","customAlias":"demolink"}'

curl -s -o /dev/null -w '%{http_code}\n' $BASE/demolink        # 302
curl -s -o /dev/null -w '%{http_code}\n' $BASE/nosuchkey       # 404
```

�������ӣ�`expiresAt` ����󣩣�

```bash
EXPIRES=$(date -u -d '+2 seconds' +%Y-%m-%dT%H:%M:%SZ)
curl -s -X POST $BASE/api/v1/urls -H 'Content-Type: application/json' -H "Authorization: Bearer $TOKEN" \
  -d "{\"longUrl\":\"https://example.com/x\",\"customAlias\":\"expirelink\",\"expiresAt\":\"$EXPIRES\"}"
sleep 3 && curl -s -o /dev/null -w '%{http_code}\n' $BASE/expirelink   # 410
```

## 2. ������ȴ�����

```bash
for i in $(seq 1 60); do curl -s -o /dev/null -H 'Referer: https://twitter.com' $BASE/demolink; done
sleep 5   # ���������������
```

## 3. ͳ�������ݿ�˶�

```bash
curl -s "$BASE/api/v1/urls/demolink/analytics?from=2026-12-01T00:00:00Z&to=2026-12-02T00:00:00Z&granularity=HOUR" \
  -H "Authorization: Bearer $TOKEN" | python -m json.tool | head -30
```

�� SQL �˶�ͬһ�����ڣ����ֱ�����ȣ���

```bash
docker exec -it urlshortener-postgres psql -U urlshortener -d urlshortener -c "
  select count(*) as pv
  from click_events ce join urls u on u.id = ce.url_id
  where u.short_code = 'demolink'
    and ce.clicked_at >= '2026-12-01T00:00:00Z' and ce.clicked_at < '2026-12-02T00:00:00Z';"
```

��Ͱ�˶ԣ�

```bash
docker exec -it urlshortener-postgres psql -U urlshortener -d urlshortener -c "
  select date_trunc('hour', clicked_at at time zone 'UTC') as bucket, count(*)
  from click_events ce join urls u on u.id = ce.url_id
  where u.short_code = 'demolink' group by 1 order by 1;"
```

## 4. �ظ�Ͷ��ֻ��һ��

```bash
docker exec -it urlshortener-postgres psql -U urlshortener -d urlshortener -c "
  select event_id, count(*) from click_events group by event_id having count(*) > 1;"   # 0 ��
```

����λ�㣺

```bash
MSYS_NO_PATHCONV=1 docker exec urlshortener-kafka /opt/kafka/bin/kafka-consumer-groups.sh \
  --bootstrap-server localhost:9092 --describe --group smartlink-stats
```

`LAG` Ϊ 0 ��ʾ��׷ƽ��ͳ�ƽӿڵ� `integrity.known=true` �� `integrity.lag` ��˶�Ӧ��

## 5. ����

```bash
for i in $(seq 1 8); do
  curl -s -o /dev/null -w '%{http_code} ' -X POST $BASE/api/v1/urls \
    -H 'Content-Type: application/json' -H 'X-Forwarded-For: 203.0.113.9' \
    -d "{\"longUrl\":\"https://example.com/q$i\"}"
done; echo    # ǰ 5 �� 201��֮�� 429
```

## 6. MCP����ʵ�ͻ��ˣ�

ʹ�� Node.js �� MCP SDK��`TOKEN` ��Ӧ `demolink` �������ߣ�`OTHER_TOKEN` ��Ӧ��һ���û���

```bash
npm install --no-save --package-lock=false @modelcontextprotocol/sdk
node scripts/mcp-client.mjs "$BASE" "$TOKEN" demolink "$OTHER_TOKEN"
```

�ͻ���������֡����֡��������ߵ��úͼ�Ȩ������ȱ���Ʒ��� `401`��ԽȨ���󷵻� MCP ���ߴ��� [���潻��](evidence/mcp-client.txt)

## 7. AI ����

```bash
curl -s -X POST $BASE/api/ai/analysis -H 'Content-Type: application/json' -H "Authorization: Bearer $TOKEN" \
  -d '{"shortKey":"demolink","question":"������������������ʲô�仯��"}'
```

Ĭ��ʹ�����߽ű�ģ�ͣ�`app.ai.mode=offline`���������� `model.provider=offline`��`limitations` ��ȷ��ע��
����ʵģ��ʱ���� `AI_MODE=deepseek`��`AI_PROVIDER=deepseek` �� `DEEPSEEK_API_KEY`��

������� `facts.pv` ��� 3 �� SQL �� `pv` ������ȣ�`evidence` �̶�Ϊ E1�����ڣ���E2�����ߣ���E3�����򣩡�E4�������ԣ���

## 8. �۲�

```bash
docker compose --profile observability up -d
# Grafana http://localhost:3000 �� SmartLink �Ǳ��̣���ת QPS/�ӳ١��������С���¡���������¼��������ѡ�AI ״̬
# Jaeger  http://localhost:16686 �� service=urlshortener

bash scripts/trace-check.sh    # ��ӡ���һ����ת trace �� span �ṹ
```

һ����ת trace ����������`http get /{shortCode}`��server���� `cache.url.get`��internal���� `get`��client��Redis��
�� `smartlink.url-clicks.v1 send`��producer�������Ѳ����� `event.batch.persist`��consumer��ͬһ trace����

������������һ�� trace��`http post /api/ai/analysis`��server���� ���ߵ��õ�ͳ�Ʋ�ѯ��

## 9. Redis ���Ͻ������ֶ���

```bash
docker pause urlshortener-redis
for i in 1 2 3 4 5; do curl -s -o /dev/null -w '%{http_code} ' $BASE/demolink; done; echo   # 302 �� 503���������� 404/500
docker unpause urlshortener-redis
curl -s -o /dev/null -w '%{http_code}\n' $BASE/demolink                                       # �ָ� 302
```

## 9.1 ����ʵ�飨��ʵ Broker��

```bash
bash scripts/kafka-experiments.sh        # DLT�����ݿ��жϡ�Broker �жϡ��ύ�� ACK ǰ�жϡ�����Ϣ����
```

ԭʼ����� `docs/evidence/kafka-exp-*.txt`��

## 10. ѹ��

```bash
jmeter -n -t benchmarks/smartlink-redirect.jmx -Jcode=demolink -Jthreads=50 -Jduration=60 \
       -l benchmarks/raw/redirect-50t.jtl -e -o benchmarks/raw/report-50t
```

������**��������Ͽ���**��`APP_BLOOM_ENABLED=false`��`APP_CACHE_SINGLE_FLIGHT_ENABLED=false`��
�Ż���ΪĬ�����á��ű���ͬʱ��¼���������ڵ����ݿ��ѯ����������`urlshortener_db_lookups_total`����
������ִ�мƻ��� `benchmarks/RESULTS.md` �� `docs/evidence/explain-window.txt`��
