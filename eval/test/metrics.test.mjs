import test from 'node:test';
import assert from 'node:assert/strict';
import { aggregate, keyCoverage, validateJudgment } from '../metrics.mjs';

test('失败任务留在检出与完成分母，基线专有不适用指标为 null', () => {
  const rows = [
    { defect: true, completed: true, detected: true, falsePositive: false, evidence: null },
    { defect: true, completed: false, detected: false, falsePositive: false, evidence: null },
    { defect: false, completed: true, detected: false, falsePositive: true, evidence: null },
  ];
  const result = aggregate(rows);
  assert.deepEqual(result.detection, { numerator: 1, denominator: 2, rate: 0.5 });
  assert.deepEqual(result.completion, { numerator: 2, denominator: 3, rate: 2 / 3 });
  assert.equal(result.evidence, null);
  assert.equal(result.falsePositive.rate, 1);
});
test('判分绑定原报告且索引有效，未复核结果不能输出识别分数', () => {
  assert.throws(() => validateJudgment({ reportSha256: 'old', rationale: 'checked', matchedFindingIndexes: [0] }, 1, 'new'));
  assert.throws(() => validateJudgment({ reportSha256: 'same', rationale: 'checked', matchedFindingIndexes: [9] }, 1, 'same'));
  assert.equal(aggregate([{ defect: true, completed: true, semanticReviewed: false }]).detection, null);
});
test('关键证据覆盖要求同版本同文件范围，部分重叠不足以覆盖契约', () => {
  const key = [{ path: 'A.java', side: 'TARGET', startLine: 3, endLine: 8 }];
  assert.equal(keyCoverage(key, [{ ...key[0], endLine: 7 }]).numerator, 0);
  assert.equal(keyCoverage(key, [{ ...key[0], startLine: 1, endLine: 12 }]).numerator, 1);
  assert.equal(keyCoverage(key, [{ ...key[0], side: 'BASE' }]).numerator, 0);
  assert.equal(keyCoverage(key, [{ ...key[0], endLine: 20, truncated: true }]).numerator, 1);
});
