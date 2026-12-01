package moderation

import (
	"context"

	"connectrpc.com/connect"
	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"github.com/google/uuid"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func (s *service) SendStaffChat(ctx context.Context, req *connect.Request[v1.SendStaffChatRequest]) (*connect.Response[v1.SendStaffChatResponse], error) {
	r := req.Msg
	if !serverPattern.MatchString(r.SenderName) || !validateText(r.Message, 1024, true) {
		return nil, invalid("a valid sender name and message of at most 1024 bytes are required")
	}
	id, err := uuid.NewV7()
	if err != nil {
		return nil, err
	}
	now := s.now().UTC()
	err = s.mutate(ctx, now, func(tx Transaction) error {
		return enqueue(ctx, tx, SubjectStaffChat, &v1.StaffChatEvent{
			EventId: id.String(), SenderName: r.SenderName, Message: r.Message, SentAt: timestamppb.New(now),
		})
	})
	return connect.NewResponse(&v1.SendStaffChatResponse{}), err
}
