package us.jcedeno.nexus.proxy.social;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import us.jcedeno.nexus.client.social.SocialClient;
import us.jcedeno.nexus.proto.v1.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SocialCommandsTest {
    private static final String ALEX = "00000000-0000-0000-0000-000000000001";
    private static final String STEVE = "00000000-0000-0000-0000-000000000002";
    private static final String PARTY = "10000000-0000-0000-0000-00000000000f";
    private static final PlayerRef SENDER = PlayerRef.newBuilder().setName("Steve").setUuid(STEVE).build();

    @Test void sendsLiteralDmAsynchronouslyAndReturnsEvidence() {
        var api = mock(SocialClient.class);
        var pending = new CompletableFuture<SendSocialMessageResponse>();
        var request = SendSocialMessageRequest.newBuilder().setActorUuid(ALEX).setTarget("Steve").setText("<red>hello").build();
        when(api.sendMessage(request)).thenReturn(pending);
        var output = new ArrayList<Component>();
        var task = commands(api).run("msg", ALEX, new String[]{"Steve", "<red>hello"}, output::add);
        assertThat(task).isNotDone();
        assertThat(output).isEmpty();
        pending.complete(SendSocialMessageResponse.newBuilder().setRecipient(SENDER).setEvidenceRef("social:dm:123").build());
        assertThat(task).isCompleted();
        assertThat(output).hasSize(1);
        assertThat(PlainTextComponentSerializer.plainText().serialize(output.getFirst())).contains("Steve: <red>hello");
        assertThat(output.getFirst().children()).anyMatch(child -> ClickEvent.copyToClipboard("social:dm:123").equals(child.clickEvent()));
        verify(api).sendMessage(request);
    }

    @Test void partyListPresentsBothInvitationActions() {
        var api = mock(SocialClient.class);
        when(api.getParty(GetSocialPartyRequest.newBuilder().setActorUuid(ALEX).build())).thenReturn(
                CompletableFuture.completedFuture(GetSocialPartyResponse.newBuilder()
                        .addInvitations(SocialInvitation.newBuilder().setSender(SENDER).setGroupId(PARTY)).build()));
        var output = new ArrayList<Component>();
        commands(api).run("party", ALEX, new String[]{"list"}, output::add).join();
        assertThat(output).hasSize(1);
        assertThat(output.getFirst().children().stream().map(Component::clickEvent))
                .contains(ClickEvent.runCommand("/party accept " + PARTY), ClickEvent.runCommand("/party deny " + PARTY));
    }

    @Test void validatesArgumentsAndCompletesPrivacySettings() {
        var api = mock(SocialClient.class);
        var output = new ArrayList<Component>();
        commands(api).run("guild", ALEX, new String[]{"create", "TAG"}, output::add).join();
        assertThat(output).containsExactly(Component.text("social-usage-guild"));
        verifyNoInteractions(api);
        assertThat(SocialCommands.suggestions("friend", new String[]{"settings", "messages", "fr"})).isEqualTo(List.of("friends"));
        assertThat(SocialCommands.suggestions("party", new String[]{"pr"})).containsExactly("promote");
        assertThat(SocialCommands.suggestions("msg", new String[]{"ste"})).isNull();
    }

    private static SocialCommands commands(SocialClient api) {
        return new SocialCommands(api, SocialCommandsTest::render, LoggerFactory.getLogger(SocialCommandsTest.class));
    }

    private static Component render(String key, String[] values) {
        String template = switch (key) {
            case "social-dm-to" -> "To <name>: <message>";
            case "social-party-invite" -> "<name> invited you.";
            default -> key;
        };
        var tags = TagResolver.builder();
        for (int i = 0; i < values.length; i += 2) tags.resolver(Placeholder.unparsed(values[i], values[i+1]));
        return MiniMessage.miniMessage().deserialize(template, tags.build());
    }
}
