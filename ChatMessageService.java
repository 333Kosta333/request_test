package ru.sber.cs.supplier.portal.chat.service;

import static ru.sber.cs.supplier.portal.chat.constants.messages.ExceptionMessage.ACTION_FORBIDDEN;
import static ru.sber.cs.supplier.portal.chat.constants.messages.ExceptionMessage.FILES_IS_EMPTY;
import static ru.sber.cs.supplier.portal.chat.constants.messages.ExceptionMessage.NOT_FOUND_BY_KEY;
import static ru.sber.cs.supplier.portal.chat.constants.messages.ExceptionMessage.SERVICE_AI_AGENT_UNAVAILABLE;
import static ru.sber.cs.supplier.portal.chat.constants.messages.ExceptionMessage.SERVICE_ATTACHMENT_DOWNLOAD_ERROR;

import dto.api.ByteArrayAttachment;
import dto.api.ChatMessageCreateDto;
import dto.api.ChatMessageEditDto;
import dto.inner.SystemMessageCreateDto;
import enums.ChatRoomType;
import enums.MessageType;
import enums.ResponderType;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.domain.Page;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import ru.sber.cs.core.odata.jpa.adapter.handler.jpa.JpaAdapter;
import ru.sber.cs.supplier.portal.chat.authorization.context.AuthorizedUserContext;
import ru.sber.cs.supplier.portal.chat.authorization.context.BasedMessageAccessContext;
import ru.sber.cs.supplier.portal.chat.authorization.enums.UserRole;
import ru.sber.cs.supplier.portal.chat.authorization.service.ChatAuthorizationService;
import ru.sber.cs.supplier.portal.chat.entity.ChatAttachmentEntity;
import ru.sber.cs.supplier.portal.chat.entity.ChatEntity;
import ru.sber.cs.supplier.portal.chat.entity.ChatMessageEntity;
import ru.sber.cs.supplier.portal.chat.entity.ChatMessageEntity.MessageRole;
import ru.sber.cs.supplier.portal.chat.entity.ChatMessageEntity.MessageStatus;
import ru.sber.cs.supplier.portal.chat.entity.ChatMessageEntity.MessageVisibility;
import ru.sber.cs.supplier.portal.chat.entity.ChatUserEntity;
import ru.sber.cs.supplier.portal.chat.enums.MessageOperation;
import ru.sber.cs.supplier.portal.chat.exception.AttachmentException;
import ru.sber.cs.supplier.portal.chat.exception.ExternalServiceUnavailableException;
import ru.sber.cs.supplier.portal.chat.exception.ForbiddenException;
import ru.sber.cs.supplier.portal.chat.exception.NotFoundException;
import ru.sber.cs.supplier.portal.chat.integration.AttachmentService;
import ru.sber.cs.supplier.portal.chat.integration.ai.AiAgentHelper;
import ru.sber.cs.supplier.portal.chat.integration.ai.AiInvocationResult;
import ru.sber.cs.supplier.portal.chat.integration.ai.client.dto.AiAgentResponseDto;
import ru.sber.cs.supplier.portal.chat.mapper.ChatMessageMapper;
import ru.sber.cs.supplier.portal.chat.mapper.utils.AttachmentMapUtil;
import ru.sber.cs.supplier.portal.chat.service.persistence.ChatAttachmentPersistenceService;
import ru.sber.cs.supplier.portal.chat.service.persistence.ChatMessagePersistenceService;
import ru.sber.cs.supplier.portal.chat.service.persistence.ChatMessagePersistenceService.UpdateChatProps;
import ru.sber.cs.supplier.portal.chat.service.persistence.ChatParticipantPersistenceService;
import ru.sber.cs.supplier.portal.chat.service.persistence.ChatPersistenceService;
import ru.sber.cs.supplier.portal.chat.utils.ServiceUtils;

/**
 * Служба для работы с сообщениями в чате.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatMessageService {
    public static final String ERROR_GET_MESSAGE_BY_UUID = "GetMessageByUuid";

    private final ChatMessageMapper messageMapper;
    private final ChatPersistenceService chatPersistenceService;
    private final ChatMessagePersistenceService chatMessagePersistenceService;
    private final ChatParticipantPersistenceService chatParticipantPersistenceService;
    private final ChatAttachmentPersistenceService attachmentPersistenceService;
    private final AttachmentService attachmentService;
    private final ChatAuthorizationService chatAuthorizationService;
    private final AiAgentHelper aiAgentHelper;

    /**
     * Создать новое сообщение в чате с синхронным вызовом сервисов.
     * Для AI возвращает список сообщений.
     */
    public ChatMessageEntity createMessageText(@NonNull UUID chatUuid,
                                               @NonNull ChatMessageCreateDto createDto,
                                               @NonNull AuthorizedUserContext authorizedUser) {
        ChatMessageEntity chatMessage = prepareCreateMessageText(chatUuid, createDto, authorizedUser);
        Set<MessageOperation> operations = MessageOperation.determine(chatMessage, false);
        return callSaveTextMessage(chatMessage, operations, authorizedUser);
    }

    /**
     * Создать новое сообщение в чате с асинхронным вызовом сервисов.
     */
    public List<ChatMessageEntity> createMessageTextWithResponse(@NonNull UUID chatUuid,
                                                                 @NonNull ChatMessageCreateDto createDto,
                                                                 @NonNull AuthorizedUserContext authorizedUser) {
        log.info("createMessageTextWithResponse >> chatUuid={}", chatUuid);

        ChatMessageEntity chatMessage = prepareCreateMessageText(chatUuid, createDto, authorizedUser);
        Set<MessageOperation> operations = MessageOperation.determine(chatMessage, true);
        ChatMessageEntity aiRequestMessage = callSaveTextMessage(chatMessage, operations, authorizedUser);

        // Отправка запроса к АИ
        if (operations.contains(MessageOperation.AI_REQUEST_LATER)) {
            // Если возникает ошибка с АИ агентом, то просто формируем технический ответ.
            AiInvocationResult aiAgentResponse = aiAgentHelper.callSupervisorNextChat(chatMessage.getChat(),
                    aiRequestMessage,
                    authorizedUser);

            // сохранить сообщение от AI
            aiRequestMessage.setAiRepeatable(aiAgentResponse.needRetry());
            MessageType messageType = aiAgentResponse.needRetry() ? MessageType.SYSTEM : MessageType.AI_RESPONSE;

            ChatMessageEntity aiResponseMessage = saveMessageAiResponse(chatMessage.getChat(),
                    aiRequestMessage,
                    messageType,
                    aiAgentResponse.response());

            return List.of(aiRequestMessage, aiResponseMessage);
        }
        return List.of(aiRequestMessage);
    }

    /**
     * Вызов методов создания текстового сообщения.
     */
    private ChatMessageEntity callSaveTextMessage(ChatMessageEntity chatMessage,
                                                  Set<MessageOperation> operations,
                                                  AuthorizedUserContext authorizedUser) {

        UpdateChatProps updateChatProps = prepareUpdateChatProps(chatMessage);
        return chatMessagePersistenceService.createTextMessage(chatMessage,
                operations,
                updateChatProps,
                chatMessage.getChat().getType(),
                authorizedUser);
    }

    /**
     * Создать новое сообщение в чате и загрузить файлы.
     */
    public ChatMessageEntity createMessageFile(@NonNull UUID chatUuid,
                                               @Nullable ChatMessageCreateDto createDto,
                                               @NonNull List<MultipartFile> files,
                                               @NonNull AuthorizedUserContext authorizedUser) {
        if (files.stream().anyMatch(MultipartFile::isEmpty)) {
            throw new AttachmentException(FILES_IS_EMPTY);
        }

        // Проверяем, что отправитель является участником чата
        ChatEntity chat = chatPersistenceService.getChatByIdAndUser(chatUuid,
                authorizedUser,
                new ForbiddenException(ACTION_FORBIDDEN));
        // Проверяем, что пользователь может отправлять сообщения в чате
        ServiceUtils.checkTrue(chatAuthorizationService.canUploadFile(chat.getParticipants(), authorizedUser),
                new ForbiddenException(ACTION_FORBIDDEN));

        // Если не передано содержимое, то создаем пустое
        ChatMessageCreateDto createMessageDto = Objects.requireNonNullElse(createDto,
                new ChatMessageCreateDto()
                        .setContent(""));

        // Получить сообщение, на которое отвечаем. Если передано сообщение, то проверяем его валидность
        ChatMessageEntity replyTo = getReplyMessage(chat.getUuid(),
                createMessageDto.getReplyToMessageUuid(),
                authorizedUser);

        //Создадим или получим пользователя отправителя
        String roleId = chatAuthorizationService.getRoleId(chat.getParticipants(), authorizedUser);
        ChatUserEntity sender = chatParticipantPersistenceService.createParticipantUser(chat, authorizedUser, roleId);

        ChatMessageEntity chatMessage = messageMapper.toEntity(createMessageDto,
                chat,
                replyTo,
                sender);
        chatMessage.setVisibility(MessageVisibility.GLOBAL);
        // Комната ai-agent на текущий момент не рассматривается. Тип сообщения всегда FILE
        chatMessage.setType(MessageType.FILE);
        chatMessage.setStatus(MessageStatus.IN_PROGRESS);

        // Установим роль
        UserRole senderRole = chatAuthorizationService.getUserRole(chat.getParticipants(), authorizedUser);
        chatMessage.setSenderRole(senderRole.toString());

        chatMessagePersistenceService.createInitialFileMessage(chatMessage);
        try {
            Set<ChatAttachmentEntity> chatAttachments = attachmentService.uploadFile(
                    chatMessage.getUuid().toString(),
                    files,
                    authorizedUser.getUuid().toString(),
                    authorizedUser.getFullName());
            // сохраняем ссылки на вложения
            chatAttachments.forEach(attachment -> {
                attachment.setChat(chat);
                attachment.setMessage(chatMessage);
            });
            chatMessage.setAttachments(chatAttachments);
            chatMessage.setStatus(MessageStatus.DONE);

            return chatMessagePersistenceService.completeFileMessage(chatMessage, authorizedUser);
        } catch (Exception e) {
            log.error("Ошибка при загрузке файлов: ", e);
            chatMessage.setStatus(MessageStatus.ERROR);
            // ToDo: придумать нормальный алгоритм формирования ошибок
            String errorContent = Stream.of(chatMessage.getContent(), "Ошибка загрузки файла")
                    .filter(StringUtils::isEmpty)
                    .map(String::trim)
                    .collect(Collectors.joining(". "));
            chatMessage.setContent(errorContent);
            chatMessagePersistenceService.failFileMessage(chatMessage, authorizedUser);
        }
        return chatMessage;
    }

    /**
     * Создать решение.
     */
    public ChatMessageEntity createMessageSolution(ChatEntity chat,
                                                   ChatMessageCreateDto createDto,
                                                   AuthorizedUserContext authorizedUser) {
        ChatMessageEntity replyTo = getReplyMessage(chat.getUuid(), createDto.getReplyToMessageUuid(), authorizedUser);

        //Создадим или получим пользователя отправителя
        ChatUserEntity sender = chatParticipantPersistenceService.createParticipantUser(chat,
                authorizedUser,
                UserRole.SUPPORT.name());

        ChatMessageEntity chatMessage = messageMapper.toEntity(createDto,
                chat,
                replyTo,
                sender);
        chatMessage.setVisibility(MessageVisibility.GLOBAL);
        chatMessage.setStatus(MessageStatus.DONE);
        chatMessage.setType(MessageType.TEXT);
        chatMessage.setMessageRole(MessageRole.SOLUTION);
        String senderRole = UserRole.SUPPORT.name();
        chatMessage.setSenderRole(senderRole);
        return chatMessagePersistenceService.createTextMessage(chatMessage,
                Set.of(),
                null,
                chat.getType(),
                authorizedUser);
    }

    /**
     * Создать новое сообщение в чате, как ответ от Ai агента.
     */
    public void createMessageAiResponse(@NonNull ChatEntity chat,
                                        UUID replyToUuid,
                                        boolean aiNeedRetry,
                                        AiAgentResponseDto aiAgentResponse) {
        AuthorizedUserContext authorizedUser = AuthorizedUserContext.createAiAgentUser();

        ChatMessageEntity replyTo = getReplyMessage(chat.getUuid(), replyToUuid, authorizedUser);
        replyTo.setAiRepeatable(aiNeedRetry);
        MessageType messageType = aiNeedRetry ? MessageType.SYSTEM : MessageType.AI_RESPONSE;

        saveMessageAiResponse(chat, replyTo, messageType, aiAgentResponse);
    }

    /**
     * Создать системное сообщение в чате.
     */
    public void createMessageSystem(@NonNull ChatEntity chat,
                                    SystemMessageCreateDto createDto,
                                    AuthorizedUserContext authorizedUser) {

        //Создадим или получим пользователя
        ChatUserEntity sender = chatParticipantPersistenceService.createParticipantUser(chat,
                authorizedUser,
                UserRole.SYSTEM.name());

        ChatMessageEntity chatMessage = messageMapper.toEntity(createDto,
                chat,
                sender);
        chatMessage.setVisibility(MessageVisibility.GLOBAL);
        chatMessage.setStatus(MessageStatus.DONE);
        chatMessage.setType(MessageType.SYSTEM);
        chatMessage.setSenderRole(UserRole.SYSTEM.name());
        chatMessage.setCreatedBy(authorizedUser.getUuid());
        chatMessage.setMessageRole(MessageRole.NONE);

        chatMessagePersistenceService.createMessageSystem(chatMessage, authorizedUser);
    }

    /**
     * Редактировать сообщение в чате.
     */
    @NonNull
    public ChatMessageEntity update(@NonNull UUID messageUuid,
                                    @NonNull ChatMessageEditDto editDto,
                                    @NonNull AuthorizedUserContext authorizedUser) {
        // Получаем сообщение(сообщение должно быть пользователя)
        ChatMessageEntity message = ServiceUtils.checkFound(chatMessagePersistenceService.getMessageByUuid(messageUuid),
                new NotFoundException(NOT_FOUND_BY_KEY, "EditMessage", messageUuid));
        UUID chatUuid = message.getChat().getUuid();
        ChatEntity chat = chatPersistenceService.getChatByIdAndUser(chatUuid, authorizedUser,
                new ForbiddenException(ACTION_FORBIDDEN));
        Map<UUID, Long> countReplies = chatMessagePersistenceService
                .countRepliesByOriginalMessageUuids(Set.of(messageUuid));

        // Проверяем, что пользователь может редактировать сообщение в чате
        BasedMessageAccessContext accessContext = new BasedMessageAccessContext(
                message.getUuid(),
                countReplies,
                List.of(),
                message.getSender().getUuid(),
                authorizedUser);
        ServiceUtils.checkTrue(chatAuthorizationService.canEditMessage(
                        accessContext,
                        chat.getParticipants(),
                        authorizedUser),
                new ForbiddenException(ACTION_FORBIDDEN));

        message.setContent(editDto.getContent());

        return chatMessagePersistenceService.update(chatUuid, message, authorizedUser);
    }

    /**
     * Удалить сообщение из чата(помечает как удаленное).
     */
    public void delete(@NonNull UUID messageUuid,
                       @NonNull AuthorizedUserContext authorizedUser) {
        // Получаем сообщение(сообщение должно быть пользователя)
        ChatMessageEntity message = ServiceUtils.checkFound(chatMessagePersistenceService.getMessageByUuid(messageUuid),
                new NotFoundException(NOT_FOUND_BY_KEY, "DeleteMessage", messageUuid));
        UUID chatUuid = message.getChat().getUuid();
        ChatEntity chat = chatPersistenceService.getChatByIdAndUser(message.getChat().getUuid(), authorizedUser,
                new ForbiddenException(ACTION_FORBIDDEN));
        Map<UUID, Long> countReplies = chatMessagePersistenceService
                .countRepliesByOriginalMessageUuids(Set.of(messageUuid));

        // Проверяем, что пользователь может удалить сообщение в чате
        BasedMessageAccessContext accessContext = new BasedMessageAccessContext(
                message.getUuid(),
                countReplies,
                message.getAttachments(),
                message.getSender().getUuid(),
                authorizedUser);
        ServiceUtils.checkTrue(chatAuthorizationService.canDeleteMessage(accessContext,
                        chat.getParticipants(), authorizedUser),
                new ForbiddenException(ACTION_FORBIDDEN));

        chatMessagePersistenceService.deleteSoft(chatUuid, message, authorizedUser);
    }

    /**
     * Получить список сообщений чата.
     */
    public Page<ChatMessageEntity> findMessages(UUID chatUuid,
                                                JpaAdapter jpaContext,
                                                AuthorizedUserContext authorizedUser) {
        Optional<ChatEntity> chatByIdAndUser = chatPersistenceService.getChatByIdAndUser(chatUuid, authorizedUser);
        if (chatByIdAndUser.isEmpty()) {
            return Page.empty();
        }
        ChatEntity chat = chatByIdAndUser.get();
        // Проверяем, что пользователь может читать сообщения чата
        if (!chatAuthorizationService.canReadMessage(chat.getParticipants(), authorizedUser)) {
            return Page.empty();
        }


        return chatMessagePersistenceService.findMessagesByChatUuidAndUser(
                chatUuid,
                authorizedUser,
                jpaContext.pageable());
    }

    /**
     * Пометка всех непрочитанных сообщений прочтенными.
     */
    public List<ChatMessageEntity> markMessagesAsRead(List<UUID> messageUuids,
                                                      AuthorizedUserContext authorizedUser) {
        List<ChatMessageEntity> messageEntities = chatMessagePersistenceService
                .findMessagesByUuids(messageUuids);
        // Сохраняем события просмотра
        chatMessagePersistenceService
                .markMessagesAsRead(messageEntities, authorizedUser.getUuid(), authorizedUser);

        return messageEntities;
    }

    /**
     * Получить информацию о сообщении по идентификатору.
     */
    public ChatMessageEntity getMessageByChatUuidAndMessageUuidAndUser(UUID chatUuid,
                                                                       UUID messageUuid,
                                                                       AuthorizedUserContext authorizedUser) {
        return ServiceUtils.checkFound(chatMessagePersistenceService
                        .getMessageByChatUuidAndMessageUuidAndUser(chatUuid, messageUuid, authorizedUser),
                new NotFoundException(NOT_FOUND_BY_KEY, "GetMessage", messageUuid));
    }

    /**
     * Получить сообщение, на которое отвечаем.
     */
    public ChatMessageEntity getReplyMessage(@NonNull UUID chatUuid,
                                             @Nullable UUID replyToUuid,
                                             @Nullable AuthorizedUserContext authorizedUser) {
        ChatMessageEntity replyTo = null;
        // Если это ответ на сообщение
        if (replyToUuid != null) {
            replyTo = ServiceUtils.checkFound(chatMessagePersistenceService.getMessageToReply(chatUuid, replyToUuid),
                    new NotFoundException(NOT_FOUND_BY_KEY, "ReplayMessage", replyToUuid));

            // Проверяем, удалено ли сообщение, на которое отвечаем
            if (replyTo.isDeleted()) {
                log.info("User {} is replying to deleted message {}",
                        authorizedUser == null ? "unknown" : authorizedUser.getUuid(),
                        replyToUuid);
            }
        }
        return replyTo;
    }

    /**
     * Получить вложение к сообщению чата по идентификатору.
     */
    public ByteArrayAttachment getAttachmentValueByUuid(@NonNull UUID chatUuid,
                                                        @NonNull UUID fileUuid,
                                                        @NonNull AuthorizedUserContext authorizedUser) {
        // Проверяем, что пользователь является участником чата
        ChatEntity chat = chatPersistenceService.getChatByIdAndUser(chatUuid,
                authorizedUser,
                new ForbiddenException(ACTION_FORBIDDEN));

        // Проверяем, что пользователь может скачивать вложения в чате(читать сообщение)
        ServiceUtils.checkTrue(chatAuthorizationService.canGetAttachment(chat.getParticipants(), authorizedUser),
                new ForbiddenException(ACTION_FORBIDDEN));

        // Проверяем, что вложение существует
        ChatAttachmentEntity attachment = ServiceUtils.checkFound(
                attachmentPersistenceService.get(fileUuid),
                new NotFoundException(NOT_FOUND_BY_KEY, "AttachmentByUuid", fileUuid));

        // Получаем файл
        ByteArrayAttachment file = new ByteArrayAttachment()
                .setName(AttachmentMapUtil.mapFileName(attachment))
                .setExtension(attachment.getExtension())
                .setMimeType(AttachmentMapUtil.mapMimeType(attachment.getExtension()))
                .setSize(attachment.getSize())
                .setResource(
                        ServiceUtils.checkFound(attachmentService.getFileByUuid(fileUuid, authorizedUser),
                                new ExternalServiceUnavailableException(SERVICE_ATTACHMENT_DOWNLOAD_ERROR))
                );

        // Сохраняем события скачивания файла
        attachmentPersistenceService.saveAttachmentEventFileRead(chatUuid, fileUuid, authorizedUser);

        return file;
    }

    /**
     * Удалить вложение к сообщению чата по идентификатору.
     */
    public void deleteAttachment(@NonNull UUID fileUuid,
                                 @NonNull AuthorizedUserContext authorizedUser) {
        // Проверяем, что пользователь является участником чата
        ChatAttachmentEntity attachment = ServiceUtils.checkFound(attachmentPersistenceService.get(fileUuid),
                new NotFoundException(NOT_FOUND_BY_KEY, "Attachment", fileUuid));
        UUID messageUuid = attachment.getMessage().getUuid();
        ChatMessageEntity message = ServiceUtils.checkFound(chatMessagePersistenceService.getMessageByUuid(messageUuid),
                new NotFoundException(NOT_FOUND_BY_KEY, "Attachment", fileUuid));
        UUID chatUuid = message.getChat().getUuid();
        ChatEntity chat = chatPersistenceService.getChatByIdAndUser(chatUuid, authorizedUser,
                new ForbiddenException(ACTION_FORBIDDEN));
        Map<UUID, Long> countReplies = chatMessagePersistenceService
                .countRepliesByOriginalMessageUuids(Set.of(message.getUuid()));
        BasedMessageAccessContext accessContext = new BasedMessageAccessContext(
                message.getUuid(),
                countReplies,
                List.of(),
                message.getSender().getUuid(),
                authorizedUser);

        // Проверяем, что пользователь может удалять вложения в чате(удалять сообщение)
        ServiceUtils.checkTrue(chatAuthorizationService.canDeleteAttachment(
                        accessContext,
                        chat.getParticipants(), authorizedUser),
                new ForbiddenException(ACTION_FORBIDDEN));

        attachmentPersistenceService.delete(chatUuid, message.getUuid(), fileUuid, authorizedUser);
    }

    /**
     * Повторно вызывать АИ.
     */
    public ChatMessageEntity callAiRetry(UUID messageUuid, AuthorizedUserContext authorizedUser) {
        // Получаем сообщение, на которое отвечаем(текст запроса)
        ChatMessageEntity replyTo = ServiceUtils.checkFound(chatMessagePersistenceService.getMessageByUuid(messageUuid),
                new NotFoundException(NOT_FOUND_BY_KEY, ERROR_GET_MESSAGE_BY_UUID, messageUuid));
        if (!replyTo.isAiRepeatable()) {
            throw new ForbiddenException(ACTION_FORBIDDEN);
        }

        ChatEntity chat = ServiceUtils.checkFound(
                chatPersistenceService.getChatByUuid(replyTo.getChat().getUuid()),
                new NotFoundException(NOT_FOUND_BY_KEY, "GetChatToRetry", NOT_FOUND_BY_KEY));

        AiInvocationResult aiAgentResponse = aiAgentHelper.callSupervisorNextRetry(chat, replyTo, authorizedUser);
        if (aiAgentResponse.isSuccess()) {
            replyTo.setAiRepeatable(false);
            MessageType messageType = MessageType.AI_RESPONSE;
            // сохранить сообщение от AI
            return saveMessageAiResponse(
                    chat,
                    replyTo,
                    messageType,
                    aiAgentResponse.response());
        } else {
            throw new ExternalServiceUnavailableException(SERVICE_AI_AGENT_UNAVAILABLE);
        }
    }

    /**
     * Подготовка текста к созданию.
     */
    @NonNull
    private ChatMessageEntity prepareCreateMessageText(UUID chatUuid,
                                                       ChatMessageCreateDto createDto,
                                                       AuthorizedUserContext authorizedUser) {
        // Проверяем, что отправитель является участником чата
        ChatEntity chat = chatPersistenceService.getChatByIdAndUser(chatUuid,
                authorizedUser,
                new ForbiddenException(ACTION_FORBIDDEN));
        // Проверяем, что пользователь может отправлять сообщения в чате
        ServiceUtils.checkTrue(chatAuthorizationService.canCreateTextMessage(chat.getParticipants(), authorizedUser),
                new ForbiddenException(ACTION_FORBIDDEN));

        ChatMessageEntity replyTo = getReplyMessage(chat.getUuid(), createDto.getReplyToMessageUuid(), authorizedUser);

        //Создадим или получим пользователя отправителя
        String roleId = chatAuthorizationService.getRoleId(chat.getParticipants(), authorizedUser);
        ChatUserEntity sender = chatParticipantPersistenceService.createParticipantUser(chat, authorizedUser, roleId);

        ChatMessageEntity chatMessage = messageMapper.toEntity(createDto,
                chat,
                replyTo,
                sender);
        chatMessage.setVisibility(MessageVisibility.GLOBAL);
        MessageType messageType = MessageType.TEXT;
        MessageStatus messageStatus = MessageStatus.DONE;
        // Для комнаты ai-agent тип сообщения всегда AI_REQUEST
        if (chat.getResponderType().equals(ResponderType.AI_AGENT)) {
            messageType = MessageType.AI_REQUEST;
            messageStatus = MessageStatus.IN_PROGRESS;
        }
        chatMessage.setStatus(messageStatus);
        chatMessage.setType(messageType);

        // Установим роль
        UserRole senderRole = chatAuthorizationService.getUserRole(chat.getParticipants(), authorizedUser);
        chatMessage.setSenderRole(senderRole.toString());
        return chatMessage;
    }

    /**
     * Создаёт сообщение ответа от ИИ агента.
     */
    private ChatMessageEntity saveMessageAiResponse(ChatEntity chat,
                                                    ChatMessageEntity replyTo,
                                                    MessageType messageType,
                                                    AiAgentResponseDto aiAgentResponse) {
        // Пользователь AI
        AuthorizedUserContext authorizedUser = AuthorizedUserContext.createAiAgentUser();

        //Создадим или получим пользователя
        ChatUserEntity sender = chatParticipantPersistenceService.createParticipantUser(chat,
                authorizedUser,
                UserRole.AI_AGENT.name());

        ChatMessageEntity chatMessage = messageMapper.toEntity(
                chat,
                replyTo,
                sender,
                aiAgentResponse);
        chatMessage.setVisibility(MessageVisibility.GLOBAL);
        chatMessage.setStatus(MessageStatus.DONE);
        chatMessage.setType(messageType);
        chatMessage.setSenderRole(UserRole.AI_AGENT.name());
        chatMessage.setCreatedBy(authorizedUser.getUuid());

        UpdateChatProps updateChatProps = prepareUpdateChatProps(chat, chatMessage, aiAgentResponse);
        return chatMessagePersistenceService
                .saveAiResponseMessage(chatMessage, replyTo, updateChatProps, authorizedUser);
    }

    /**
     * Получение обновления инициализации чата.
     */
    private UpdateChatProps prepareUpdateChatProps(ChatMessageEntity chatMessage) {
        if (chatMessage.getChat().isInitialized()) {
            return null;
        }

        String name = ChatRoomType.CS_SUPPORT.equals(chatMessage.getChat().getType())
                ? chatMessage.getContent()
                : null;

        return new UpdateChatProps(
                chatMessage.getChat().getUuid(),
                name
        );
    }

    /**
     * Получение обновления заголовка чата.
     */
    protected UpdateChatProps prepareUpdateChatProps(ChatEntity chat,
                                                     ChatMessageEntity chatMessage,
                                                     AiAgentResponseDto aiAgentResponse) {
        log.debug("UpdateChatProps >> chatName = {}, ai-ChatTitle = {}",
                chat.getName(), aiAgentResponse.getChatTitle());
        // Имя чата заполнено и AI не прислал название - выход
        if (!StringUtils.isEmpty(chat.getName()) && StringUtils.isEmpty(aiAgentResponse.getChatTitle())) {
            return null;
        }

        String cleanedChatName = cleanString(chat.getName());
        String cleanedNewChatName = cleanString(aiAgentResponse.getChatTitle());
        log.debug("UpdateChatProps >> cleanedChatName = {}, cleanedNewChatName = {}",
                cleanedChatName, cleanedNewChatName);

        // Имя чата пусто и AI не прислал название - новое имя = сообщение
        if (StringUtils.isEmpty(cleanedNewChatName)) {
            cleanedNewChatName = StringUtils.abbreviate(cleanString(chatMessage.getContent()), 60);
            log.info("UpdateChatProps >> message cleanedNewChatName = {}",
                    cleanedNewChatName);
        }

        // Новое значение совпадают с текущим - выход
        if (StringUtils.equalsIgnoreCase(cleanedChatName, cleanedNewChatName)) {
            return null;
        }

        log.debug("UpdateChatProps << newChatName = {}", cleanedNewChatName);
        return new UpdateChatProps(chat.getUuid(), cleanedNewChatName);
    }

    /**
     * Очищает строку: удаляет непечатаемые символы, заменяет последовательности пробельных
     * на одиночные пробелы, обрезает начало и конец, приводит к нижнему регистру.
     */
    protected String cleanString(@Nullable String input) {
        if (StringUtils.isEmpty(input)) {
            return "";
        }

        return input
                .replaceAll("\\p{Cntrl}", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }
}
