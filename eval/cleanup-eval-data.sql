-- 清理评测数据：文件名包含 EVAL- 的上传合同及其风险、要素。
-- 用法：mysql --default-character-set=utf8mb4 -u<user> -p lawdata < eval/cleanup-eval-data.sql
-- 注意：只匹配评测文件命名，不会影响正常台账；执行前可先用 SELECT 确认范围。

USE lawdata;

SELECT id, file_path, review_time
FROM contract_info
WHERE file_path LIKE '%EVAL-%';

DELETE FROM risk_item
WHERE contract_id IN (
    SELECT id FROM (
        SELECT id FROM contract_info WHERE file_path LIKE '%EVAL-%'
    ) t
);

DELETE FROM contract_element
WHERE contract_id IN (
    SELECT id FROM (
        SELECT id FROM contract_info WHERE file_path LIKE '%EVAL-%'
    ) t
);

DELETE FROM contract_info
WHERE file_path LIKE '%EVAL-%';
