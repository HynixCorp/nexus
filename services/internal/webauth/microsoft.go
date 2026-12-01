package webauth

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"

	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
)

// Endpoints overrides upstream URLs for hermetic tests.
type Endpoints struct {
	Authorize, Token, Xbox, XSTS, MinecraftLogin, MinecraftProfile, PlayerLookup string
}

func (e Endpoints) withDefaults() Endpoints {
	return Endpoints{
		Authorize:        valueOr(e.Authorize, "https://login.microsoftonline.com/consumers/oauth2/v2.0/authorize"),
		Token:            valueOr(e.Token, "https://login.microsoftonline.com/consumers/oauth2/v2.0/token"),
		Xbox:             valueOr(e.Xbox, "https://user.auth.xboxlive.com/user/authenticate"),
		XSTS:             valueOr(e.XSTS, "https://xsts.auth.xboxlive.com/xsts/authorize"),
		MinecraftLogin:   valueOr(e.MinecraftLogin, "https://api.minecraftservices.com/authentication/login_with_xbox"),
		MinecraftProfile: valueOr(e.MinecraftProfile, "https://api.minecraftservices.com/minecraft/profile"),
		PlayerLookup:     valueOr(e.PlayerLookup, "https://api.minecraftservices.com/minecraft/profile/lookup/name/"),
	}
}

func valueOr(value, fallback string) string {
	if value == "" {
		return fallback
	}
	return value
}

const xboxScope = "XboxLive.signin"

type providerError struct{ status int }

func (e providerError) Error() string {
	return fmt.Sprintf("identity provider returned HTTP %d", e.status)
}

func (s *Service) minecraftPlayer(ctx context.Context, code, verifier string) (*v1.PlayerRef, error) {
	form := url.Values{
		"client_id": {s.config.MicrosoftClientID}, "client_secret": {s.config.MicrosoftClientSecret},
		"redirect_uri": {s.redirectURI()}, "grant_type": {"authorization_code"}, "code": {code},
		"scope": {xboxScope}, "code_verifier": {verifier},
	}
	var access struct {
		Token string `json:"access_token"`
	}
	if err := s.upstream(ctx, s.endpoints.Token, "application/x-www-form-urlencoded", "", strings.NewReader(form.Encode()), &access); err != nil {
		return nil, err
	}
	if access.Token == "" {
		return nil, errors.New("missing Microsoft access token")
	}
	type xboxRequest struct {
		Properties   any
		RelyingParty string
		TokenType    string
	}
	var xbox struct{ Token string }
	if err := s.upstreamJSON(ctx, s.endpoints.Xbox, xboxRequest{
		Properties:   map[string]string{"AuthMethod": "RPS", "SiteName": "user.auth.xboxlive.com", "RpsTicket": "d=" + access.Token},
		RelyingParty: "http://auth.xboxlive.com", TokenType: "JWT",
	}, &xbox); err != nil {
		return nil, err
	}
	if xbox.Token == "" {
		return nil, errors.New("missing Xbox user token")
	}
	var xsts struct {
		Token         string
		DisplayClaims struct {
			XUI []struct{ UHS string }
		}
	}
	if err := s.upstreamJSON(ctx, s.endpoints.XSTS, xboxRequest{
		Properties:   map[string]any{"SandboxId": "RETAIL", "UserTokens": []string{xbox.Token}},
		RelyingParty: "rp://api.minecraftservices.com/", TokenType: "JWT",
	}, &xsts); err != nil {
		return nil, err
	}
	if xsts.Token == "" || len(xsts.DisplayClaims.XUI) != 1 || xsts.DisplayClaims.XUI[0].UHS == "" {
		return nil, errors.New("missing Xbox identity")
	}
	access.Token = ""
	if err := s.upstreamJSON(ctx, s.endpoints.MinecraftLogin, map[string]string{
		"identityToken": "XBL3.0 x=" + xsts.DisplayClaims.XUI[0].UHS + ";" + xsts.Token,
	}, &access); err != nil {
		return nil, err
	}
	if access.Token == "" {
		return nil, errors.New("missing Minecraft access token")
	}
	return s.readPlayer(ctx, s.endpoints.MinecraftProfile, access.Token)
}

func (s *Service) readPlayer(ctx context.Context, endpoint, bearer string) (*v1.PlayerRef, error) {
	var profile struct{ ID, Name string }
	if err := s.upstream(ctx, endpoint, "", bearer, nil, &profile); err != nil {
		return nil, err
	}
	return normalizePlayer(profile.ID, profile.Name)
}

func (s *Service) upstreamJSON(ctx context.Context, endpoint string, payload, response any) error {
	encoded, err := json.Marshal(payload)
	if err != nil {
		return err
	}
	return s.upstream(ctx, endpoint, "application/json", "", bytes.NewReader(encoded), response)
}

func (s *Service) upstream(ctx context.Context, endpoint, contentType, bearer string, body io.Reader, response any) error {
	method := http.MethodGet
	if body != nil {
		method = http.MethodPost
	}
	request, err := http.NewRequestWithContext(ctx, method, endpoint, body)
	if err != nil {
		return err
	}
	request.Header.Set("Accept", "application/json")
	if contentType != "" {
		request.Header.Set("Content-Type", contentType)
	}
	if endpoint == s.endpoints.Xbox || endpoint == s.endpoints.XSTS {
		request.Header.Set("x-xbl-contract-version", "1")
	}
	if bearer != "" {
		request.Header.Set("Authorization", "Bearer "+bearer)
	}
	result, err := s.client.Do(request)
	if err != nil {
		return err
	}
	defer result.Body.Close()
	if result.StatusCode != http.StatusOK {
		return providerError{status: result.StatusCode}
	}
	return json.NewDecoder(io.LimitReader(result.Body, 256<<10)).Decode(response)
}
