package controlplane

import (
	"errors"
	"net/http"
	"net/url"
	"strings"
)

const defaultSourceURL = "https://github.com/HynixCorp/nexus"

func sourceURL(configured string) (string, error) {
	if strings.TrimSpace(configured) == "" {
		return defaultSourceURL, nil
	}
	u, err := url.Parse(strings.TrimSpace(configured))
	if err != nil || u.Hostname() == "" || u.User != nil || (u.Scheme != "http" && u.Scheme != "https") {
		return "", errors.New("NEXUS_SOURCE_URL must be an absolute HTTP(S) URL without credentials")
	}
	return u.String(), nil
}

func (s *Service) sourceOffer(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	http.Redirect(w, r, s.config.SourceURL, http.StatusFound)
}
