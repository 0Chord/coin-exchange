import { maxLong, type Market, type OrderPolicy } from "./market-catalog";

export function tickAt({ priceBands }: OrderPolicy, price: bigint): bigint {
  for (let index = priceBands.length - 1; index > 0; index--) {
    if (price >= priceBands[index].fromInclusive) return priceBands[index].tick;
  }
  return priceBands[0].tick;
}

export function limitPreview(market: Market, price: bigint, quantity: bigint) {
  const policy = market.orderPolicy;
  if (!policy) return;
  const minimum = policy.priceBands[0].fromInclusive;
  const tick = tickAt(policy, price);
  const higher = price < minimum ? minimum : (price / tick + 1n) * tick;
  // At a boundary the previous valid price belongs to the lower band.
  const previousTick = tickAt(policy, price - 1n);
  const lower = price > minimum ? (price - 1n) / previousTick * previousTick : undefined;
  const amounts = price >= minimum && price % tick === 0n
    ? limitAmounts(policy, price, quantity, BigInt(market.quantityStep), market.baseAssetScale)
    : undefined;
  return { minimum, tick, lower, higher: higher <= maxLong ? higher : undefined, amounts };
}

function limitAmounts(policy: OrderPolicy, price: bigint, quantity: bigint, step: bigint, baseScale: number) {
  // Catalog validation guarantees a whole number of quote atoms for every step.
  const amountPerStep = price * step / (10n ** BigInt(baseScale));
  const minimum = (policy.minimumAmount + amountPerStep - 1n) / amountPerStep * step;
  const maximum = policy.maximumAmount / amountPerStep * step;
  return {
    minimum,
    maximum: maximum <= maxLong ? maximum : maxLong / step * step,
    total: quantity > 0n && quantity % step === 0n ? quantity / step * amountPerStep : undefined,
  };
}
