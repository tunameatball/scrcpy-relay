//go:build !cgo || noaudioenc

package audioenc

// cgo 없이(또는 noaudioenc) 빌드하면 부호기가 없다: Hub 는 flac·opus 를 바란 시청자에게 raw 를 보내고 attach OK 에 raw 로 알린다.

func NewFlac() (Encoder, error) { return nil, ErrUnavailable }
func NewOpus() (Encoder, error) { return nil, ErrUnavailable }
