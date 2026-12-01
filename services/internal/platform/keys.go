package platform

import (
	"bytes"
	"crypto/ed25519"
	"crypto/x509"
	"encoding/pem"
	"errors"
)

// ParseEd25519Private parses a PKCS#8 Ed25519 PEM or base64-encoded private key or seed.
func ParseEd25519Private(raw []byte) (ed25519.PrivateKey, error) {
	if block, rest := pem.Decode(raw); block != nil {
		if block.Type != "PRIVATE KEY" || len(bytes.TrimSpace(rest)) != 0 {
			return nil, errors.New("expected one PKCS#8 private key")
		}
		key, err := x509.ParsePKCS8PrivateKey(block.Bytes)
		if err != nil {
			return nil, err
		}
		private, ok := key.(ed25519.PrivateKey)
		if !ok {
			return nil, errors.New("private key must be Ed25519")
		}
		return private, nil
	}
	key, err := DecodeEd25519(string(raw))
	if err != nil {
		return nil, err
	}
	switch len(key) {
	case ed25519.SeedSize:
		return ed25519.NewKeyFromSeed(key), nil
	case ed25519.PrivateKeySize:
		private := ed25519.NewKeyFromSeed(key[:ed25519.SeedSize])
		if !bytes.Equal(private, key) {
			return nil, errors.New("Ed25519 private key contains an inconsistent public key")
		}
		return private, nil
	default:
		return nil, errors.New("invalid Ed25519 private key length")
	}
}

// ParseEd25519Public parses a PKIX Ed25519 public PEM or a base64-encoded public key.
func ParseEd25519Public(raw []byte) (ed25519.PublicKey, error) {
	if block, rest := pem.Decode(raw); block != nil {
		if block.Type != "PUBLIC KEY" || len(bytes.TrimSpace(rest)) != 0 {
			return nil, errors.New("expected one PKIX public key")
		}
		key, err := x509.ParsePKIXPublicKey(block.Bytes)
		if err != nil {
			return nil, err
		}
		public, ok := key.(ed25519.PublicKey)
		if !ok {
			return nil, errors.New("public key must be Ed25519")
		}
		return public, nil
	}
	key, err := DecodeEd25519(string(raw))
	if err != nil {
		return nil, err
	}
	if len(key) != ed25519.PublicKeySize {
		return nil, errors.New("invalid Ed25519 public key length")
	}
	return ed25519.PublicKey(key), nil
}
