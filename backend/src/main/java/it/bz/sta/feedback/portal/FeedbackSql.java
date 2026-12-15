package it.bz.sta.feedback.portal;

/** SQL fragments producing a report with the related rows the portal displays. */
final class FeedbackSql {
    private FeedbackSql() {}

    /** JSON for one stop_feedback row aliased {@code f}, nested like the former PostgREST select. */
    static final String ROW_JSON = """
            to_jsonb(f) || jsonb_build_object(
              'bus_stops', (select jsonb_build_object('name_de', b.name_de, 'name_it', b.name_it, 'name_en', b.name_en,
                  'municipality', b.municipality, 'municipality_de', b.municipality_de, 'municipality_it', b.municipality_it)
                from public.bus_stops b where b.id = f.bus_stop_id),
              'stop_points', (select jsonb_build_object('point_number', sp.point_number, 'name_de', sp.name_de, 'name_it', sp.name_it)
                from public.stop_points sp where sp.id = f.stop_point_id),
              'stop_feedback_categories', coalesce((select jsonb_agg(jsonb_build_object('category_slug', c.category_slug,
                  'feedback_categories', jsonb_build_object('label_de', d.label_de, 'label_it', d.label_it, 'label_en', d.label_en))
                  order by d.sort_order)
                from public.stop_feedback_categories c join public.feedback_categories d on d.slug = c.category_slug
                where c.feedback_id = f.id), '[]'::jsonb),
              'stop_feedback_photos', coalesce((select jsonb_agg(jsonb_build_object('id', ph.id, 'storage_path', ph.storage_path) order by ph.created_at)
                from public.stop_feedback_photos ph where ph.feedback_id = f.id), '[]'::jsonb),
              'feedback_replies', (select to_jsonb(r) from public.feedback_replies r where r.feedback_id = f.id)
            )""";

    /** Reply filter shared by the inbox and the CSV export: ? = 'all' | 'replied' | 'unreplied' (bound twice). */
    static final String REPLY_FILTER = """
            (? = 'all' or ((? = 'replied') = exists (select 1 from public.feedback_replies r where r.feedback_id = f.id)))""";
}
