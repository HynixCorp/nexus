package v1alpha1

import "encoding/json"

// Wire presence distinguishes an explicit zero (disable) from an omitted template override.
// The integer fields remain source-compatible with existing controllers.
type persistenceSpecWire PersistenceSpec

func (v PersistenceSpec) MarshalJSON() ([]byte, error) {
	out := struct {
		persistenceSpecWire
		BackupIntervalSeconds *int32 `json:"backupIntervalSeconds,omitempty"`
	}{persistenceSpecWire: persistenceSpecWire(v)}
	if v.BackupIntervalSecondsSet || v.BackupIntervalSeconds != 0 {
		out.BackupIntervalSeconds = &v.BackupIntervalSeconds
	}
	return json.Marshal(out)
}
func (v *PersistenceSpec) UnmarshalJSON(data []byte) error {
	var in struct {
		persistenceSpecWire
		BackupIntervalSeconds *int32 `json:"backupIntervalSeconds,omitempty"`
	}
	if err := json.Unmarshal(data, &in); err != nil {
		return err
	}
	*v = PersistenceSpec(in.persistenceSpecWire)
	if in.BackupIntervalSeconds != nil {
		v.BackupIntervalSeconds = *in.BackupIntervalSeconds
		v.BackupIntervalSecondsSet = *in.BackupIntervalSeconds == 0
	}
	return nil
}

type lifecycleSpecWire LifecycleSpec

func (v LifecycleSpec) MarshalJSON() ([]byte, error) {
	out := struct {
		lifecycleSpecWire
		IdleTimeoutSeconds *int32 `json:"idleTimeoutSeconds,omitempty"`
		MaxLifetimeSeconds *int32 `json:"maxLifetimeSeconds,omitempty"`
	}{lifecycleSpecWire: lifecycleSpecWire(v)}
	if v.IdleTimeoutSecondsSet || v.IdleTimeoutSeconds != 0 {
		out.IdleTimeoutSeconds = &v.IdleTimeoutSeconds
	}
	if v.MaxLifetimeSecondsSet || v.MaxLifetimeSeconds != 0 {
		out.MaxLifetimeSeconds = &v.MaxLifetimeSeconds
	}
	return json.Marshal(out)
}
func (v *LifecycleSpec) UnmarshalJSON(data []byte) error {
	var in struct {
		lifecycleSpecWire
		IdleTimeoutSeconds *int32 `json:"idleTimeoutSeconds,omitempty"`
		MaxLifetimeSeconds *int32 `json:"maxLifetimeSeconds,omitempty"`
	}
	if err := json.Unmarshal(data, &in); err != nil {
		return err
	}
	*v = LifecycleSpec(in.lifecycleSpecWire)
	if in.IdleTimeoutSeconds != nil {
		v.IdleTimeoutSeconds = *in.IdleTimeoutSeconds
		v.IdleTimeoutSecondsSet = *in.IdleTimeoutSeconds == 0
	}
	if in.MaxLifetimeSeconds != nil {
		v.MaxLifetimeSeconds = *in.MaxLifetimeSeconds
		v.MaxLifetimeSecondsSet = *in.MaxLifetimeSeconds == 0
	}
	return nil
}
