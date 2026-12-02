package main

import (
	"encoding/json"
	"net/http"
	"net/url"
	"strings"
	"time"
	"unicode"
)

type checkoutRequest struct {
	Method      string `json:"method"`
	Base        bool   `json:"base"`
	SKU         string `json:"sku"`
	ExpectedRub int64  `json:"expected_rub"`
}

func (a *App) handleCheckout(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	reply := func(payload obj) { json.NewEncoder(w).Encode(payload) }
	fail := func(message string) { reply(obj{"message": message}) }
	if r.Context().Value(nativeAssetRequest{}) != true {
		http.Error(w, "native window required", http.StatusForbidden)
		return
	}
	var request checkoutRequest
	d := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1024))
	d.DisallowUnknownFields()
	if err := d.Decode(&request); err != nil {
		fail("Некорректный запрос оплаты")
		return
	}
	a.mu.Lock()
	rawToken := a.s.Token
	a.mu.Unlock()
	token, err := ParseToken(rawToken)
	if err != nil {
		fail("Откройте приложение и войдите в аккаунт")
		return
	}
	if request.Method == "stars" {
		openBrowser("https://t.me/lite404bot?start=stars_renew_none")
		reply(obj{"ok": true})
		return
	}

	var payload []byte
	switch request.Method {
	case "catalog":
		payload = []byte(`{"method":"catalog"}`)
	case "sbp", "crypto":
		if request.ExpectedRub <= 0 || len(request.SKU) > 24 {
			fail("Некорректный запрос оплаты")
			return
		}
		payload, _ = json.Marshal(request)
	default:
		fail("Некорректный запрос оплаты")
		return
	}
	result, err := requestApp(token, hwid(), "/app/v1/checkout", payload, 45*time.Second)
	if err != nil {
		fail(err.Error())
		return
	}
	a.mu.Lock()
	accountChanged := a.s.Token != rawToken
	a.mu.Unlock()
	if accountChanged {
		fail("Аккаунт изменился")
		return
	}
	if request.Method == "catalog" {
		var catalog obj
		if json.Unmarshal(result, &catalog) != nil || catalog["ok"] != true {
			fail("Не удалось загрузить цены")
			return
		}
		reply(catalog)
		return
	}
	var checkout struct {
		OK  bool   `json:"ok"`
		URL string `json:"url"`
	}
	if json.Unmarshal(result, &checkout) != nil || !checkout.OK || !checkoutURLValid(checkout.URL) {
		fail("Не удалось открыть оплату. Попробуйте позже.")
		return
	}
	openBrowser(checkout.URL)
	reply(obj{"ok": true})
}

func checkoutURLValid(value string) bool {
	u, err := url.Parse(value)
	return err == nil && u.Scheme == "https" && u.Hostname() != "" && u.User == nil &&
		!strings.ContainsRune(value, '\\') && strings.IndexFunc(value, func(r rune) bool {
		return unicode.IsSpace(r) || unicode.IsControl(r)
	}) < 0
}
