package provider

// Price is one model's code-owned list price in USD per 1M tokens. Input is the
// base prompt price; Cache is the discounted cached-prompt price.
type Price struct {
	InputPer1M  float64
	OutputPer1M float64
	CachePer1M  float64
}

// prices is the fixed price table keyed by provider/model. Unknown models are
// not guessed: CostUSD returns 0.
var prices = map[string]Price{
	"opencode-go/deepseek-v4.1-flash": {InputPer1M: 0.14, OutputPer1M: 0.28, CachePer1M: 0.014},
	"kimi-code/k3.1-pro":              {InputPer1M: 0.60, OutputPer1M: 2.50, CachePer1M: 0.06},
	"kimi-code/k3.2-flash":            {InputPer1M: 0.20, OutputPer1M: 0.80, CachePer1M: 0.02},
}

// LookupPrice resolves the code-owned price for one provider/model pair.
func LookupPrice(providerID, modelID string) (Price, bool) {
	p, ok := prices[providerID+"/"+modelID]
	return p, ok
}

// CostUSD computes the USD cost of one Worker's cumulative usage. Reported
// cache hits are priced at the cached rate and excluded from the base input
// price; unknown models or invalid counts return 0.
func CostUSD(providerID, modelID string, inputTokens, outputTokens, cacheTokens int) float64 {
	price, ok := LookupPrice(providerID, modelID)
	if !ok {
		return 0
	}
	if inputTokens < 0 {
		inputTokens = 0
	}
	if outputTokens < 0 {
		outputTokens = 0
	}
	if cacheTokens < 0 {
		cacheTokens = 0
	}
	if cacheTokens > inputTokens {
		cacheTokens = inputTokens
	}
	cost := float64(inputTokens-cacheTokens)*price.InputPer1M +
		float64(cacheTokens)*price.CachePer1M +
		float64(outputTokens)*price.OutputPer1M
	return cost / 1_000_000
}
