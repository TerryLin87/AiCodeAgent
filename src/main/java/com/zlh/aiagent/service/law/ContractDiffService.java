package com.zlh.aiagent.service.law;

import com.zlh.aiagent.data.entity.law.ContractInfo;
import com.zlh.aiagent.jpa.law.ContractInfoRepository;
import com.zlh.aiagent.utils.NameNormalizer;
import com.zlh.aiagent.utils.TenantContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 合同版本比对：按条款/句子做 LCS diff，输出新增、删除与修改对照。
 */
@Service
public class ContractDiffService {

    private static final int MAX_CLAUSES = 1500;
    private static final double MODIFIED_THRESHOLD = 0.35;

    @Autowired
    private ContractInfoRepository contractInfoRepository;

    @Autowired
    private ContractDocumentClient documentClient;

    public List<Map<String, Object>> versions(Long contractId) {
        ContractInfo current = getContract(contractId);
        List<ContractInfo> all = loadVersions(current);
        List<Map<String, Object>> list = new ArrayList<>();
        for (ContractInfo info : all) {
            list.add(versionSummary(info));
        }
        return list;
    }

    public Map<String, Object> diff(Long contractId, Long baseId) {
        ContractInfo target = getContract(contractId);
        ContractInfo base;
        if (baseId != null) {
            base = getContract(baseId);
            if (base.getId().equals(target.getId())) {
                throw new IllegalArgumentException("请选择不同的基准版本");
            }
        } else {
            base = findPrevious(target);
            if (base == null) {
                throw new IllegalArgumentException("没有可对比的历史版本，请先选择基准版本");
            }
        }

        String baseText = documentClient.readText(base.getFilePath());
        String targetText = documentClient.readText(target.getFilePath());
        List<String> baseClauses = splitClauses(baseText);
        List<String> targetClauses = splitClauses(targetText);

        boolean truncated = baseClauses.size() > MAX_CLAUSES || targetClauses.size() > MAX_CLAUSES;
        if (baseClauses.size() > MAX_CLAUSES) {
            baseClauses = baseClauses.subList(0, MAX_CLAUSES);
        }
        if (targetClauses.size() > MAX_CLAUSES) {
            targetClauses = targetClauses.subList(0, MAX_CLAUSES);
        }

        DiffResult result = diffClauses(baseClauses, targetClauses);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("baseClauses", baseClauses.size());
        summary.put("targetClauses", targetClauses.size());
        summary.put("added", result.added.size());
        summary.put("removed", result.removed.size());
        summary.put("modified", result.modified.size());
        summary.put("unchanged", result.unchanged);
        summary.put("truncated", truncated);

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("success", true);
        map.put("baseVersion", versionSummary(base));
        map.put("targetVersion", versionSummary(target));
        map.put("summary", summary);
        map.put("added", result.added);
        map.put("removed", result.removed);
        map.put("modified", result.modified);
        return map;
    }

    private DiffResult diffClauses(List<String> base, List<String> target) {
        int m = base.size();
        int n = target.size();
        int[][] dp = new int[m + 1][n + 1];
        for (int i = m - 1; i >= 0; i--) {
            for (int j = n - 1; j >= 0; j--) {
                if (equalClause(base.get(i), target.get(j))) {
                    dp[i][j] = dp[i + 1][j + 1] + 1;
                } else {
                    dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1]);
                }
            }
        }

        // ops: 0=equal, 1=delete(base), 2=insert(target)
        List<int[]> ops = new ArrayList<>();
        int i = 0;
        int j = 0;
        while (i < m && j < n) {
            if (equalClause(base.get(i), target.get(j))) {
                ops.add(new int[]{0, i++, j++});
            } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                ops.add(new int[]{1, i++, -1});
            } else {
                ops.add(new int[]{2, -1, j++});
            }
        }
        while (i < m) {
            ops.add(new int[]{1, i++, -1});
        }
        while (j < n) {
            ops.add(new int[]{2, -1, j++});
        }

        DiffResult result = new DiffResult();
        int k = 0;
        while (k < ops.size()) {
            if (ops.get(k)[0] == 0) {
                result.unchanged++;
                k++;
                continue;
            }
            List<Integer> deletes = new ArrayList<>();
            List<Integer> inserts = new ArrayList<>();
            while (k < ops.size() && ops.get(k)[0] != 0) {
                int[] op = ops.get(k);
                if (op[0] == 1) {
                    deletes.add(op[1]);
                } else {
                    inserts.add(op[2]);
                }
                k++;
            }
            int pairs = Math.min(deletes.size(), inserts.size());
            for (int p = 0; p < pairs; p++) {
                String baseText = base.get(deletes.get(p));
                String targetText = target.get(inserts.get(p));
                double similarity = similarity(baseText, targetText);
                if (similarity >= MODIFIED_THRESHOLD) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("baseIndex", deletes.get(p) + 1);
                    item.put("targetIndex", inserts.get(p) + 1);
                    item.put("baseText", baseText);
                    item.put("targetText", targetText);
                    item.put("similarity", Math.round(similarity * 1000) / 1000.0);
                    result.modified.add(item);
                } else {
                    result.removed.add(item(deletes.get(p) + 1, baseText));
                    result.added.add(item(inserts.get(p) + 1, targetText));
                }
            }
            for (int p = pairs; p < deletes.size(); p++) {
                result.removed.add(item(deletes.get(p) + 1, base.get(deletes.get(p))));
            }
            for (int p = pairs; p < inserts.size(); p++) {
                result.added.add(item(inserts.get(p) + 1, target.get(inserts.get(p))));
            }
        }
        return result;
    }

    private List<ContractInfo> loadVersions(ContractInfo current) {
        String original = current.getOriginalFileName();
        if (original == null || original.isBlank()) {
            original = originalFileName(current.getFilePath());
        }
        String tenant = TenantContext.current();
        List<ContractInfo> list = original == null || original.isBlank()
                ? List.of()
                : contractInfoRepository.findByOriginalFileNameAndTenantIdOrderByReviewTimeDescIdDesc(original, tenant);
        if (list == null || list.isEmpty()) {
            list = contractInfoRepository.findByFilePathAndTenantIdOrderByReviewTimeDescIdDesc(
                    current.getFilePath(), tenant);
        }
        return list;
    }

    private ContractInfo findPrevious(ContractInfo current) {
        List<ContractInfo> list = loadVersions(current);
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).getId().equals(current.getId()) && i + 1 < list.size()) {
                return list.get(i + 1);
            }
        }
        return null;
    }

    private static Map<String, Object> versionSummary(ContractInfo info) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", info.getId());
        map.put("filePath", info.getFilePath());
        map.put("originalFileName", info.getOriginalFileName());
        map.put("reviewTime", info.getReviewTime());
        map.put("reportFileName", info.getReportFileName());
        map.put("playbookVersion", info.getPlaybookVersion());
        map.put("reviewProfileName", info.getReviewProfileName());
        map.put("reviewStance", info.getReviewStance());
        map.put("reviewStrictness", info.getReviewStrictness());
        return map;
    }

    private static Map<String, Object> item(int index, String text) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("index", index);
        map.put("text", text);
        return map;
    }

    private static boolean equalClause(String a, String b) {
        return normalizeLine(a).equals(normalizeLine(b));
    }

    private static double similarity(String a, String b) {
        String x = cap(normalizeLine(a), 400);
        String y = cap(normalizeLine(b), 400);
        return NameNormalizer.similarity(x, y);
    }

    private static String normalizeLine(String s) {
        return s == null ? "" : s.replaceAll("\\s+", "").trim();
    }

    private static String cap(String s, int max) {
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static List<String> splitClauses(String text) {
        List<String> list = new ArrayList<>();
        for (String line : text.replace("\r", "").split("\n+")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.length() > 180) {
                for (String s : trimmed.split("(?<=[。；;！？!?])")) {
                    if (!s.isBlank()) {
                        list.add(s.trim());
                    }
                }
            } else {
                list.add(trimmed);
            }
        }
        if (list.size() < 5) {
            list.clear();
            for (String s : text.split("(?<=[。；;！？!?\\n])")) {
                if (!s.isBlank()) {
                    list.add(s.trim());
                }
            }
        }
        return list;
    }

    private static String originalFileName(String filePath) {
        if (filePath == null) {
            return null;
        }
        String name = filePath;
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        return name.replaceFirst("^[A-Za-z0-9]{8}_", "");
    }

    private ContractInfo getContract(Long id) {
        return contractInfoRepository.findByIdAndTenantId(id, TenantContext.current())
                .orElseThrow(() -> new IllegalArgumentException("审查记录不存在: " + id));
    }

    private static final class DiffResult {
        private int unchanged;
        private final List<Map<String, Object>> added = new ArrayList<>();
        private final List<Map<String, Object>> removed = new ArrayList<>();
        private final List<Map<String, Object>> modified = new ArrayList<>();
    }
}
