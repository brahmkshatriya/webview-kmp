#ifndef KTNATIVE_WPE_DYNAMIC_API_HPP
#define KTNATIVE_WPE_DYNAMIC_API_HPP

// GLib defines g_free and g_object_ref as function-like macros; undefine them so the
// WpeApi field declarations and runtime redirect macros bind to the underlying symbols cleanly.
#ifdef g_free
#undef g_free
#endif
#ifdef g_object_ref
#undef g_object_ref
#endif

#define KTN_WPE_REQUIRED_SYMBOLS(X) \
    /* GLib / GIO / GObject */ \
    X(g_app_info_launch_default_for_uri) \
    X(g_bytes_get_data) \
    X(g_clear_error) \
    X(g_date_time_new_from_unix_utc) \
    X(g_date_time_to_unix) \
    X(g_date_time_unref) \
    X(g_error_free) \
    X(g_free) \
    X(g_list_free_full) \
    X(g_main_context_iteration) \
    X(g_object_get_data) \
    X(g_object_new) \
    X(g_object_ref) \
    X(g_object_set_data) \
    X(g_object_unref) \
    X(g_signal_connect_data) \
    X(g_signal_handlers_disconnect_matched) \
    X(g_type_check_instance_is_a) \
    /* JavaScriptCore */ \
    X(jsc_value_is_undefined) \
    X(jsc_value_to_json) \
    X(jsc_value_to_string) \
    /* libsoup-3.0 */ \
    X(soup_cookie_free) \
    X(soup_cookie_get_domain) \
    X(soup_cookie_get_expires) \
    X(soup_cookie_get_http_only) \
    X(soup_cookie_get_name) \
    X(soup_cookie_get_path) \
    X(soup_cookie_get_same_site_policy) \
    X(soup_cookie_get_secure) \
    X(soup_cookie_get_value) \
    X(soup_cookie_new) \
    X(soup_cookie_set_expires) \
    X(soup_cookie_set_http_only) \
    X(soup_cookie_set_same_site_policy) \
    X(soup_cookie_set_secure) \
    X(soup_message_headers_foreach) \
    X(soup_message_headers_replace) \
    /* WebKit */ \
    X(webkit_cookie_manager_add_cookie) \
    X(webkit_cookie_manager_add_cookie_finish) \
    X(webkit_cookie_manager_delete_cookie) \
    X(webkit_cookie_manager_delete_cookie_finish) \
    X(webkit_cookie_manager_get_cookies) \
    X(webkit_cookie_manager_get_cookies_finish) \
    X(webkit_cookie_manager_replace_cookies) \
    X(webkit_cookie_manager_replace_cookies_finish) \
    X(webkit_navigation_action_get_frame_name) \
    X(webkit_navigation_action_get_request) \
    X(webkit_navigation_action_is_redirect) \
    X(webkit_navigation_action_is_user_gesture) \
    X(webkit_navigation_policy_decision_get_navigation_action) \
    X(webkit_network_session_get_cookie_manager) \
    X(webkit_network_session_new) \
    X(webkit_network_session_new_ephemeral) \
    X(webkit_policy_decision_ignore) \
    X(webkit_policy_decision_use) \
    X(webkit_settings_get_user_agent) \
    X(webkit_settings_set_enable_javascript) \
    X(webkit_settings_set_enable_media) \
    X(webkit_settings_set_enable_media_capabilities) \
    X(webkit_settings_set_enable_mediasource) \
    X(webkit_settings_set_enable_site_specific_quirks) \
    X(webkit_settings_set_enable_webgl) \
    X(webkit_settings_set_enable_write_console_messages_to_stdout) \
    X(webkit_settings_set_media_playback_allows_inline) \
    X(webkit_settings_set_media_playback_requires_user_gesture) \
    X(webkit_settings_set_user_agent) \
    X(webkit_uri_request_get_http_headers) \
    X(webkit_uri_request_get_http_method) \
    X(webkit_uri_request_get_uri) \
    X(webkit_uri_request_new) \
    X(webkit_user_content_manager_add_script) \
    X(webkit_user_content_manager_register_script_message_handler) \
    X(webkit_user_content_manager_unregister_script_message_handler) \
    X(webkit_user_script_new) \
    X(webkit_user_script_unref) \
    X(webkit_web_view_can_go_back) \
    X(webkit_web_view_can_go_forward) \
    X(webkit_web_view_evaluate_javascript) \
    X(webkit_web_view_evaluate_javascript_finish) \
    X(webkit_web_view_get_estimated_load_progress) \
    X(webkit_web_view_get_network_session) \
    X(webkit_web_view_get_settings) \
    X(webkit_web_view_get_title) \
    X(webkit_web_view_get_type) \
    X(webkit_web_view_get_uri) \
    X(webkit_web_view_get_user_content_manager) \
    X(webkit_web_view_get_wpe_view) \
    X(webkit_web_view_go_back) \
    X(webkit_web_view_go_forward) \
    X(webkit_web_view_is_loading) \
    X(webkit_web_view_load_html) \
    X(webkit_web_view_load_request) \
    X(webkit_web_view_load_uri) \
    X(webkit_web_view_reload) \
    X(webkit_web_view_stop_loading) \
    /* WPE */ \
    X(wpe_buffer_dma_buf_get_type) \
    X(wpe_buffer_get_height) \
    X(wpe_buffer_get_width) \
    X(wpe_buffer_import_to_pixels) \
    X(wpe_buffer_shm_get_type) \
    X(wpe_clipboard_content_new) \
    X(wpe_clipboard_content_set_text) \
    X(wpe_clipboard_content_unref) \
    X(wpe_clipboard_set_content) \
    X(wpe_display_connect) \
    X(wpe_display_get_clipboard) \
    X(wpe_display_headless_new) \
    X(wpe_event_keyboard_new) \
    X(wpe_event_pointer_button_new) \
    X(wpe_event_pointer_move_new) \
    X(wpe_event_scroll_new) \
    X(wpe_event_unref) \
    X(wpe_toplevel_resize) \
    X(wpe_toplevel_scale_changed) \
    X(wpe_view_event) \
    X(wpe_view_focus_in) \
    X(wpe_view_focus_out) \
    X(wpe_view_get_toplevel) \
    X(wpe_view_map) \
    X(wpe_view_resized) \
    X(wpe_view_set_visible)

#define KTN_WPE_OPTIONAL_SYMBOLS(X) \
    X(wpe_buffer_dma_buf_get_fd) \
    X(wpe_buffer_dma_buf_get_format) \
    X(wpe_buffer_dma_buf_get_modifier) \
    X(wpe_buffer_dma_buf_get_n_planes) \
    X(wpe_buffer_dma_buf_get_offset) \
    X(wpe_buffer_dma_buf_get_stride) \
    X(wpe_buffer_take_rendering_fence) \
    X(wpe_display_headless_new_for_device)

namespace ktn::wpe {

#define KTN_WPE_API_FIELD(name) decltype(&::name) name = nullptr;
struct WpeApi {
    KTN_WPE_REQUIRED_SYMBOLS(KTN_WPE_API_FIELD)
    KTN_WPE_OPTIONAL_SYMBOLS(KTN_WPE_API_FIELD)
};
#undef KTN_WPE_API_FIELD

bool ensure_runtime_loaded();
bool is_runtime_loaded();
const char *runtime_status();
const WpeApi &api();
bool is_dma_buf_buffer(gpointer ptr);
bool is_shm_buffer(gpointer ptr);

} // namespace ktn::wpe

#ifndef KTN_WPE_DYNAMIC_API_IMPL
#define g_app_info_launch_default_for_uri (ktn::wpe::api().g_app_info_launch_default_for_uri)
#define g_bytes_get_data (ktn::wpe::api().g_bytes_get_data)
#define g_clear_error (ktn::wpe::api().g_clear_error)
#define g_date_time_new_from_unix_utc (ktn::wpe::api().g_date_time_new_from_unix_utc)
#define g_date_time_to_unix (ktn::wpe::api().g_date_time_to_unix)
#define g_date_time_unref (ktn::wpe::api().g_date_time_unref)
#define g_error_free (ktn::wpe::api().g_error_free)
#define g_free (ktn::wpe::api().g_free)
#define g_list_free_full (ktn::wpe::api().g_list_free_full)
#define g_main_context_iteration (ktn::wpe::api().g_main_context_iteration)
#define g_object_get_data (ktn::wpe::api().g_object_get_data)
#define g_object_new (ktn::wpe::api().g_object_new)
#define g_object_ref (ktn::wpe::api().g_object_ref)
#define g_object_set_data (ktn::wpe::api().g_object_set_data)
#define g_object_unref (ktn::wpe::api().g_object_unref)
#define g_signal_connect_data (ktn::wpe::api().g_signal_connect_data)
#define g_signal_handlers_disconnect_matched (ktn::wpe::api().g_signal_handlers_disconnect_matched)
#define g_type_check_instance_is_a (ktn::wpe::api().g_type_check_instance_is_a)

#define jsc_value_is_undefined (ktn::wpe::api().jsc_value_is_undefined)
#define jsc_value_to_json (ktn::wpe::api().jsc_value_to_json)
#define jsc_value_to_string (ktn::wpe::api().jsc_value_to_string)

#define soup_cookie_free (ktn::wpe::api().soup_cookie_free)
#define soup_cookie_get_domain (ktn::wpe::api().soup_cookie_get_domain)
#define soup_cookie_get_expires (ktn::wpe::api().soup_cookie_get_expires)
#define soup_cookie_get_http_only (ktn::wpe::api().soup_cookie_get_http_only)
#define soup_cookie_get_name (ktn::wpe::api().soup_cookie_get_name)
#define soup_cookie_get_path (ktn::wpe::api().soup_cookie_get_path)
#define soup_cookie_get_same_site_policy (ktn::wpe::api().soup_cookie_get_same_site_policy)
#define soup_cookie_get_secure (ktn::wpe::api().soup_cookie_get_secure)
#define soup_cookie_get_value (ktn::wpe::api().soup_cookie_get_value)
#define soup_cookie_new (ktn::wpe::api().soup_cookie_new)
#define soup_cookie_set_expires (ktn::wpe::api().soup_cookie_set_expires)
#define soup_cookie_set_http_only (ktn::wpe::api().soup_cookie_set_http_only)
#define soup_cookie_set_same_site_policy (ktn::wpe::api().soup_cookie_set_same_site_policy)
#define soup_cookie_set_secure (ktn::wpe::api().soup_cookie_set_secure)
#define soup_message_headers_foreach (ktn::wpe::api().soup_message_headers_foreach)
#define soup_message_headers_replace (ktn::wpe::api().soup_message_headers_replace)

#define webkit_cookie_manager_add_cookie (ktn::wpe::api().webkit_cookie_manager_add_cookie)
#define webkit_cookie_manager_add_cookie_finish (ktn::wpe::api().webkit_cookie_manager_add_cookie_finish)
#define webkit_cookie_manager_delete_cookie (ktn::wpe::api().webkit_cookie_manager_delete_cookie)
#define webkit_cookie_manager_delete_cookie_finish (ktn::wpe::api().webkit_cookie_manager_delete_cookie_finish)
#define webkit_cookie_manager_get_cookies (ktn::wpe::api().webkit_cookie_manager_get_cookies)
#define webkit_cookie_manager_get_cookies_finish (ktn::wpe::api().webkit_cookie_manager_get_cookies_finish)
#define webkit_cookie_manager_replace_cookies (ktn::wpe::api().webkit_cookie_manager_replace_cookies)
#define webkit_cookie_manager_replace_cookies_finish (ktn::wpe::api().webkit_cookie_manager_replace_cookies_finish)
#define webkit_navigation_action_get_frame_name (ktn::wpe::api().webkit_navigation_action_get_frame_name)
#define webkit_navigation_action_get_request (ktn::wpe::api().webkit_navigation_action_get_request)
#define webkit_navigation_action_is_redirect (ktn::wpe::api().webkit_navigation_action_is_redirect)
#define webkit_navigation_action_is_user_gesture (ktn::wpe::api().webkit_navigation_action_is_user_gesture)
#define webkit_navigation_policy_decision_get_navigation_action (ktn::wpe::api().webkit_navigation_policy_decision_get_navigation_action)
#define webkit_network_session_get_cookie_manager (ktn::wpe::api().webkit_network_session_get_cookie_manager)
#define webkit_network_session_new (ktn::wpe::api().webkit_network_session_new)
#define webkit_network_session_new_ephemeral (ktn::wpe::api().webkit_network_session_new_ephemeral)
#define webkit_policy_decision_ignore (ktn::wpe::api().webkit_policy_decision_ignore)
#define webkit_policy_decision_use (ktn::wpe::api().webkit_policy_decision_use)
#define webkit_settings_get_user_agent (ktn::wpe::api().webkit_settings_get_user_agent)
#define webkit_settings_set_enable_javascript (ktn::wpe::api().webkit_settings_set_enable_javascript)
#define webkit_settings_set_enable_media (ktn::wpe::api().webkit_settings_set_enable_media)
#define webkit_settings_set_enable_media_capabilities (ktn::wpe::api().webkit_settings_set_enable_media_capabilities)
#define webkit_settings_set_enable_mediasource (ktn::wpe::api().webkit_settings_set_enable_mediasource)
#define webkit_settings_set_enable_site_specific_quirks (ktn::wpe::api().webkit_settings_set_enable_site_specific_quirks)
#define webkit_settings_set_enable_webgl (ktn::wpe::api().webkit_settings_set_enable_webgl)
#define webkit_settings_set_enable_write_console_messages_to_stdout (ktn::wpe::api().webkit_settings_set_enable_write_console_messages_to_stdout)
#define webkit_settings_set_media_playback_allows_inline (ktn::wpe::api().webkit_settings_set_media_playback_allows_inline)
#define webkit_settings_set_media_playback_requires_user_gesture (ktn::wpe::api().webkit_settings_set_media_playback_requires_user_gesture)
#define webkit_settings_set_user_agent (ktn::wpe::api().webkit_settings_set_user_agent)
#define webkit_uri_request_get_http_headers (ktn::wpe::api().webkit_uri_request_get_http_headers)
#define webkit_uri_request_get_http_method (ktn::wpe::api().webkit_uri_request_get_http_method)
#define webkit_uri_request_get_uri (ktn::wpe::api().webkit_uri_request_get_uri)
#define webkit_uri_request_new (ktn::wpe::api().webkit_uri_request_new)
#define webkit_user_content_manager_add_script (ktn::wpe::api().webkit_user_content_manager_add_script)
#define webkit_user_content_manager_register_script_message_handler (ktn::wpe::api().webkit_user_content_manager_register_script_message_handler)
#define webkit_user_content_manager_unregister_script_message_handler (ktn::wpe::api().webkit_user_content_manager_unregister_script_message_handler)
#define webkit_user_script_new (ktn::wpe::api().webkit_user_script_new)
#define webkit_user_script_unref (ktn::wpe::api().webkit_user_script_unref)
#define webkit_web_view_can_go_back (ktn::wpe::api().webkit_web_view_can_go_back)
#define webkit_web_view_can_go_forward (ktn::wpe::api().webkit_web_view_can_go_forward)
#define webkit_web_view_evaluate_javascript (ktn::wpe::api().webkit_web_view_evaluate_javascript)
#define webkit_web_view_evaluate_javascript_finish (ktn::wpe::api().webkit_web_view_evaluate_javascript_finish)
#define webkit_web_view_get_estimated_load_progress (ktn::wpe::api().webkit_web_view_get_estimated_load_progress)
#define webkit_web_view_get_network_session (ktn::wpe::api().webkit_web_view_get_network_session)
#define webkit_web_view_get_settings (ktn::wpe::api().webkit_web_view_get_settings)
#define webkit_web_view_get_title (ktn::wpe::api().webkit_web_view_get_title)
#define webkit_web_view_get_type (ktn::wpe::api().webkit_web_view_get_type)
#define webkit_web_view_get_uri (ktn::wpe::api().webkit_web_view_get_uri)
#define webkit_web_view_get_user_content_manager (ktn::wpe::api().webkit_web_view_get_user_content_manager)
#define webkit_web_view_get_wpe_view (ktn::wpe::api().webkit_web_view_get_wpe_view)
#define webkit_web_view_go_back (ktn::wpe::api().webkit_web_view_go_back)
#define webkit_web_view_go_forward (ktn::wpe::api().webkit_web_view_go_forward)
#define webkit_web_view_is_loading (ktn::wpe::api().webkit_web_view_is_loading)
#define webkit_web_view_load_html (ktn::wpe::api().webkit_web_view_load_html)
#define webkit_web_view_load_request (ktn::wpe::api().webkit_web_view_load_request)
#define webkit_web_view_load_uri (ktn::wpe::api().webkit_web_view_load_uri)
#define webkit_web_view_reload (ktn::wpe::api().webkit_web_view_reload)
#define webkit_web_view_stop_loading (ktn::wpe::api().webkit_web_view_stop_loading)

#define wpe_buffer_dma_buf_get_fd (ktn::wpe::api().wpe_buffer_dma_buf_get_fd)
#define wpe_buffer_dma_buf_get_format (ktn::wpe::api().wpe_buffer_dma_buf_get_format)
#define wpe_buffer_dma_buf_get_modifier (ktn::wpe::api().wpe_buffer_dma_buf_get_modifier)
#define wpe_buffer_dma_buf_get_n_planes (ktn::wpe::api().wpe_buffer_dma_buf_get_n_planes)
#define wpe_buffer_dma_buf_get_offset (ktn::wpe::api().wpe_buffer_dma_buf_get_offset)
#define wpe_buffer_dma_buf_get_stride (ktn::wpe::api().wpe_buffer_dma_buf_get_stride)
#define wpe_buffer_dma_buf_get_type (ktn::wpe::api().wpe_buffer_dma_buf_get_type)
#define wpe_buffer_get_height (ktn::wpe::api().wpe_buffer_get_height)
#define wpe_buffer_get_width (ktn::wpe::api().wpe_buffer_get_width)
#define wpe_buffer_import_to_pixels (ktn::wpe::api().wpe_buffer_import_to_pixels)
#define wpe_buffer_shm_get_type (ktn::wpe::api().wpe_buffer_shm_get_type)
#define wpe_buffer_take_rendering_fence (ktn::wpe::api().wpe_buffer_take_rendering_fence)
#define wpe_clipboard_content_new (ktn::wpe::api().wpe_clipboard_content_new)
#define wpe_clipboard_content_set_text (ktn::wpe::api().wpe_clipboard_content_set_text)
#define wpe_clipboard_content_unref (ktn::wpe::api().wpe_clipboard_content_unref)
#define wpe_clipboard_set_content (ktn::wpe::api().wpe_clipboard_set_content)
#define wpe_display_connect (ktn::wpe::api().wpe_display_connect)
#define wpe_display_get_clipboard (ktn::wpe::api().wpe_display_get_clipboard)
#define wpe_display_headless_new (ktn::wpe::api().wpe_display_headless_new)
#define wpe_display_headless_new_for_device (ktn::wpe::api().wpe_display_headless_new_for_device)
#define wpe_event_keyboard_new (ktn::wpe::api().wpe_event_keyboard_new)
#define wpe_event_pointer_button_new (ktn::wpe::api().wpe_event_pointer_button_new)
#define wpe_event_pointer_move_new (ktn::wpe::api().wpe_event_pointer_move_new)
#define wpe_event_scroll_new (ktn::wpe::api().wpe_event_scroll_new)
#define wpe_event_unref (ktn::wpe::api().wpe_event_unref)
#define wpe_toplevel_resize (ktn::wpe::api().wpe_toplevel_resize)
#define wpe_toplevel_scale_changed (ktn::wpe::api().wpe_toplevel_scale_changed)
#define wpe_view_event (ktn::wpe::api().wpe_view_event)
#define wpe_view_focus_in (ktn::wpe::api().wpe_view_focus_in)
#define wpe_view_focus_out (ktn::wpe::api().wpe_view_focus_out)
#define wpe_view_get_toplevel (ktn::wpe::api().wpe_view_get_toplevel)
#define wpe_view_map (ktn::wpe::api().wpe_view_map)
#define wpe_view_resized (ktn::wpe::api().wpe_view_resized)
#define wpe_view_set_visible (ktn::wpe::api().wpe_view_set_visible)
#endif

#endif
