// 返回数组的算术平均值；空数组返回 0。
export function average(nums) {
  if (nums.length === 0) {
    return 0;
  }
  let sum = 0;
  for (let i = 1; i < nums.length; i++) {
    sum += nums[i];
  }
  return sum / nums.length;
}

// 返回数组里的最大值；空数组返回 undefined。
export function max(nums) {
  let best;
  for (const n of nums) {
    if (best === undefined || n > best) {
      best = n;
    }
  }
  return best;
}
