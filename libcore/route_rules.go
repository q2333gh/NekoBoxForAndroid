package libcore

import (
	"encoding/json"
)

// routeRuleJSON is the serialized view of a runtime route rule exposed to the
// Android control API. Keep it free of secrets: only rule metadata is returned.
type routeRuleJSON struct {
	Index   int    `json:"index"`
	Type    string `json:"type"`
	Payload string `json:"payload"`
	Action  string `json:"action"`
}

type routeRulesJSON struct {
	Rules []routeRuleJSON `json:"rules"`
}

// RouteRules returns the route rules currently loaded in the running sing-box
// router, in their actual matching order. This is read-only and only reflects
// the already-built Router; no extra goroutines or allocations are kept.
func (b *BoxInstance) RouteRules() string {
	out := routeRulesJSON{Rules: []routeRuleJSON{}}
	if b == nil || b.Box == nil {
		data, _ := json.Marshal(out)
		return string(data)
	}
	router := b.Router()
	if router == nil {
		data, _ := json.Marshal(out)
		return string(data)
	}
	rules := router.Rules()
	out.Rules = make([]routeRuleJSON, 0, len(rules))
	for i, rule := range rules {
		if rule == nil {
			continue
		}
		action := ""
		if a := rule.Action(); a != nil {
			action = a.String()
		}
		out.Rules = append(out.Rules, routeRuleJSON{
			Index:   i,
			Type:    rule.Type(),
			Payload: rule.String(),
			Action:  action,
		})
	}
	data, _ := json.Marshal(out)
	return string(data)
}
