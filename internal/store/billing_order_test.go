package store

import (
	"errors"
	"path/filepath"
	"testing"
)

func TestCanceledPaymentOrderCannotBeCompleted(t *testing.T) {
	st, err := Open(filepath.Join(t.TempDir(), "state.json"), "127.0.0.1:0", "test-admin")
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()

	order, err := st.CreatePaymentOrder(45001, "buyer", "Buyer", "pro_30d", "cryptobot")
	if err != nil {
		t.Fatal(err)
	}
	canceled, err := st.CancelPaymentOrder(order.ID)
	if err != nil || canceled.Status != "canceled" {
		t.Fatalf("cancel payment order = %+v, err=%v", canceled, err)
	}
	if _, _, err := st.CompletePaymentOrder(order.ID); !errors.Is(err, ErrOrderNotPending) {
		t.Fatalf("completion of canceled order error = %v, want ErrOrderNotPending", err)
	}
	canceledAgain, err := st.CancelPaymentOrder(order.ID)
	if err != nil || canceledAgain.Status != "canceled" {
		t.Fatalf("repeated cancel = %+v, err=%v", canceledAgain, err)
	}
}
