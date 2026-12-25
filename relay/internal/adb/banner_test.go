package adb

import "testing"

func TestBannerProp(t *testing.T) {
	redroid := "device::ro.product.name=redroid_x86_64;ro.product.model=redroid14_x86_64;ro.product.device=redroid_x86_64;features=shell_v2,cmd\x00"
	for _, c := range []struct{ banner, name, want string }{
		{redroid, "ro.product.name", "redroid_x86_64"},
		{redroid, "ro.product.model", "redroid14_x86_64"},
		{redroid, "features", "shell_v2,cmd"},
		{redroid, "ro.hardware", ""},
		{"device::ro.product.name=a=b\x00", "ro.product.name", "a=b"},
		{"device::\x00", "ro.product.name", ""},
		{"device\x00", "ro.product.name", ""},
		{"", "ro.product.name", ""},
	} {
		if got := bannerProp(c.banner, c.name); got != c.want {
			t.Errorf("%q %s: %q, want %q", c.banner, c.name, got, c.want)
		}
	}
}
