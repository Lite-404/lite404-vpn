package main

import (
	"crypto/sha256"
	"encoding/hex"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

func TestCheckoutDoesNotForwardTokenToRedirect(t *testing.T) {
	var redirects atomic.Int32
	external := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		redirects.Add(1)
		w.WriteHeader(http.StatusOK)
	}))
	defer external.Close()
	api := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/app/v1/checkout" || r.Header.Get("Authorization") != "Bearer test-checkout-token" {
			w.WriteHeader(http.StatusForbidden)
			return
		}
		http.Redirect(w, r, external.URL, http.StatusTemporaryRedirect)
	}))
	defer api.Close()
	sum := sha256.Sum256(api.Certificate().Raw)
	_, port, _ := net.SplitHostPort(api.Listener.Addr().String())
	oldPort, oldResolver := apiPort, resolveAPI
	apiPort = port
	resolveAPI = func(string) []string { return []string{"127.0.0.1"} }
	defer func() { apiPort, resolveAPI = oldPort, oldResolver }()
	token := &Token{Addr: apiDomain, FP: hex.EncodeToString(sum[:]), Key: "test-checkout-token"}
	if _, err := requestApp(token, "test", "/app/v1/checkout", []byte(`{"method":"catalog"}`), time.Second); err == nil {
		t.Fatal("expected an unexpected checkout redirect to be rejected")
	}
	if redirects.Load() != 0 {
		t.Fatal("checkout followed a redirect")
	}
}

func TestCheckoutURLValidation(t *testing.T) {
	if !checkoutURLValid("https://checkout.example/pay?id=sample") {
		t.Fatal("valid hosted checkout URL was rejected")
	}
	for _, link := range []string{
		"http://checkout.example/pay",
		"https://checkout.example@other.example/",
		"file:///tmp/test",
		"https://checkout.example/ spaces",
	} {
		if checkoutURLValid(link) {
			t.Errorf("unsafe checkout URL accepted: %q", link)
		}
	}
}
