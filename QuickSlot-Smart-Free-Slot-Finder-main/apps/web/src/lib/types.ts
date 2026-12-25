export type Role =
  | "STUDENT"
  | "FACULTY"
  | "CLUB_HEAD"
  | "COORDINATOR"
  | "ALLOCATION_FACULTY"
  | "HOD"
  | "ADMIN";

export interface User {
  id: string;
  full_name: string;
  email: string;
  role: Role;
  campus_id?: string;
  department?: string;
}

export interface Session {
  user: User;
  csrf_token: string;
}

export interface Room {
  id: string;
  code: string;
  kind: string;
  building: string;
  capacity: number | null;
  source_label?: string;
  floor?: string | null;
  has_projector?: boolean;
  has_ac?: boolean;
  has_audio?: boolean;
  verified?: boolean;
  active?: boolean;
}

export interface BusyInterval {
  start_time: string;
  end_time: string;
  title?: string;
  section?: string | null;
  group?: string | null;
}

export interface AvailableRoom extends Room {
  state: "AVAILABLE" | "OCCUPIED" | "CLOSED" | "UNKNOWN";
  reason: string;
  busy_intervals: BusyInterval[];
}

export interface PeriodPreset {
  label: string;
  start_time: string;
  end_time: string;
}

export interface Availability {
  date: string;
  rooms: AvailableRoom[];
  period_presets?: PeriodPreset[];
  coverage_notice: string;
}

export type RequestStatus =
  | "PENDING"
  | "FORWARDED"
  | "APPROVED"
  | "REJECTED"
  | "WITHDRAWN"
  | "CANCELLED";

export interface HistoryEvent {
  action?: string;
  status?: string;
  reason?: string;
  actor_name?: string;
  created_at?: string;
  at?: string;
}

export interface BookingRequest {
  id: string;
  requester_id: string;
  room_id: string;
  room_code: string;
  date: string;
  start_time: string;
  end_time: string;
  purpose: string;
  attendance: number;
  status: RequestStatus;
  requester_name: string;
  history: HistoryEvent[];
  participant_group?: string;
  required_equipment?: string;
  club_id?: string;
  club_name?: string;
}

export interface RequestInput {
  room_id: string;
  date: string;
  start_time: string;
  end_time: string;
  purpose: string;
  attendance: number;
  participant_group?: string;
  required_equipment?: string;
  club_id?: string;
}

export interface AppNotification {
  id: string;
  request_id: string;
  message: string;
  is_read: boolean;
  created_at: string;
}

export interface ManagedClub {
  id: string;
  slug: string;
  name: string;
  summary: string;
  verified: boolean;
}

export interface ScheduleSession {
  day_of_week: number;
  start_time: string;
  end_time: string;
  title: string;
  source_label?: string;
  section?: string | null;
  group?: string | null;
}

export interface RoomSchedule {
  room: Room;
  sessions: ScheduleSession[];
  coverage_notice: string;
}

export interface ImportIssue {
  code: string;
  message: string;
  session_id?: string;
  source?: Record<string, unknown>;
}

export interface ImportSession {
  id?: string;
  weekday: number;
  start_time: string;
  end_time: string;
  room_id: string | null;
  subject: string;
  faculty_ids: string[];
  section?: string | null;
  group?: string | null;
  source?: Record<string, unknown>;
}

export interface FacultyDirectoryEntry {
  id: string;
  name: string;
  verification_status?: "PENDING" | "TIMETABLE_CONFIRMED" | "VERIFIED";
  normalized_name?: string;
  initials?: string;
  source?: string;
  discovered_subjects?: string[];
  discovered_sections?: string[];
  evidence_sources?: string[];
  verification_reason?: string;
  evidence_confirmed_at?: string | null;
  verified_at?: string | null;
  mapping_status?: "MAPPED" | "UNMAPPED" | "AMBIGUOUS";
  mapped_user_id?: string | null;
}

export interface BulkConfirmFacultyResult {
  confirmed_count: number;
  confirmed_ids: string[];
  skipped_ids: string[];
  remapped_drafts: number;
  faculty: FacultyDirectoryEntry[];
}

export interface FacultyResolutionCandidates {
  faculty: FacultyDirectoryEntry;
  mapping_notes: string;
  conflicting_faculty: FacultyDirectoryEntry[];
  candidate_users: {
    id: string;
    full_name: string;
    email: string;
    role: string;
  }[];
}

export interface ImportVersion {
  id: string;
  scope_key: string;
  filename: string;
  status: "DRAFT" | "REVIEWED" | "PUBLISHED";
  valid_from: string;
  valid_until: string;
  expected_revision: number;
  version?: number;
  sessions: ImportSession[];
  issues: ImportIssue[];
  coverage_room_ids: string[];
  acknowledged: boolean;
}

// --- V2 Feature Additions ---

export interface ClashCheckResult {
  room_id: string;
  room_code: string;
  date: string;
  start_time: string;
  end_time: string;
  state: "AVAILABLE" | "OCCUPIED" | "UNKNOWN";
  has_clash: boolean;
  reason: string;
  busy_intervals: BusyInterval[];
}

export interface OverviewSummary {
  total_venues: number;
  pending_requests: number;
  confirmed_bookings: number;
  active_timetable: string;
  academic_session: string;
  institution: string;
  department: string;
}

export interface AuditLogEntry {
  id: string;
  action: string;
  entity: string;
  actor: string;
  role?: string;
  created_at: string;
}

export interface AdminStats {
  total_venues: number;
  total_users: number;
  pending_requests: number;
  confirmed_bookings: number;
  recent_audits: AuditLogEntry[];
}

export interface TeacherScheduleResult {
  teacher: { id: string; name: string };
  date: string;
  day_name?: string;
  day_of_week?: number;
  notice: string;
  incomplete_faculty_coverage?: boolean;
  unassigned_hint_sessions?: number;
  sessions: {
    start_time: string;
    end_time: string;
    subject: string;
    room_id: string | null;
    room_code: string | null;
    building: string | null;
    section?: string | null;
    group?: string | null;
  }[];
  scheduled_classes?: {
    start_time: string;
    end_time: string;
    subject: string;
    room_id: string | null;
    room_code: string | null;
    building: string | null;
    section?: string | null;
    group?: string | null;
  }[];
  free_periods?: {
    start_time: string;
    end_time: string;
    duration_minutes: number;
  }[];
  next_scheduled_class?: {
    start_time: string;
    end_time: string;
    subject: string;
    room_id: string | null;
    room_code: string | null;
    building: string | null;
    section?: string | null;
    group?: string | null;
  } | null;
}

// OS & DBMS Practical Lab Types
export interface FcfsJob {
  job_id?: string;
  jobId?: string;
  arrival_time?: number;
  arrivalTime?: number;
  burst_time?: number;
  burstTime?: number;
}

export interface FcfsMetric {
  job_id: string;
  arrival_time: number;
  burst_time: number;
  start_time: number;
  completion_time: number;
  turnaround_time: number;
  waiting_time: number;
}

export interface GanttBlock {
  job_id: string;
  start: number;
  end: number;
  duration: number;
  is_idle: boolean;
}

export interface FcfsResult {
  jobs: FcfsMetric[];
  average_turnaround_time: number;
  average_waiting_time: number;
  throughput: number;
  gantt_chart: GanttBlock[];
}

export interface DeadlockResult {
  mode: string;
  deadlock_occurred: boolean;
  coffman_conditions: Record<string, string>;
  execution_timeline: string[];
  explanation: string;
}

export interface SyncResult {
  use_mutex: boolean;
  num_threads: number;
  increments_per_thread: number;
  expected_counter: number;
  actual_counter: number;
  lost_updates: number;
  race_detected: boolean;
  critical_section_explanation: string;
}

export interface ConcurrencyRaceResult {
  total_concurrent_requests: number;
  confirmed_bookings: number;
  rejected_conflicts: number;
  exclusion_constraint_violations: number;
  execution_time_seconds: number;
  is_safe: boolean;
  verification_message: string;
}

export interface AdminAccount {
  id: string;
  full_name: string;
  email: string;
  employee_id: string;
  role: string;
  roles: string[];
  campus_id: string;
  department: string;
  active: boolean;
  status: 'ACTIVE' | 'INVITED' | 'DEACTIVATED';
  invited_at?: string;
  activated_at?: string;
  created_at: string;
  allocated_rooms?: { id: string; code: string; kind?: string; building?: string; assigned_at?: string }[];
  is_hod?: boolean;
}

export interface CreateAccountInput {
  full_name: string;
  email: string;
  employee_id?: string;
  department?: string;
  role: string;
  roles?: string[];
  room_ids?: string[];
  send_invitation?: boolean;
  temporary_password?: string;
}

export interface UpdateAccountInput {
  full_name?: string;
  employee_id?: string;
  department?: string;
  role?: string;
  roles?: string[];
}

export interface DepartmentHod {
  id: string;
  department: string;
  campus_id: string;
  user_id: string;
  user_name: string;
  user_email: string;
  employee_id: string;
  assigned_at: string;
}

export interface RoomClosure {
  id: string;
  room_id: string;
  closure_type: "TEMPORARY" | "PERMANENT";
  reason: string;
  starts_at: string;
  ends_at: string | null;
  created_by: string;
  created_by_name?: string;
  created_at: string;
  active: boolean;
}

export interface ClosureInput {
  closure_type: "TEMPORARY" | "PERMANENT";
  reason: string;
  starts_at?: string;
  ends_at?: string;
}

export interface RoomVerificationInput {
  verified?: boolean;
  capacity?: number;
  building?: string;
  floor?: string;
  has_projector?: boolean;
  has_ac?: boolean;
  has_audio?: boolean;
}

export interface FacultyMapping {
  timetable_faculty_id: string;
  faculty_name: string;
  user_id: string | null;
  user_name: string | null;
  user_email: string | null;
  status: "MAPPED" | "UNMAPPED" | "AMBIGUOUS";
  notes: string;
  mapped_at: string | null;
  mapped_by_name: string | null;
}

export interface PilotVerificationReport {
  room_summary: {
    total_rooms: number;
    verified_rooms: number;
    unverified_rooms: number;
    closed_rooms: number;
    by_kind: Record<string, number>;
  };
  faculty_summary: {
    total_timetable_faculty: number;
    mapped_count: number;
    unmapped_count: number;
    ambiguous_count: number;
  };
  timetable_summary: {
    total_revisions: number;
    published_revisions: number;
    total_sessions: number;
    sessions_in_verified_rooms: number;
    sessions_in_unverified_rooms: number;
    online_sessions?: number;
    sessions_with_unmapped_faculty: number;
    conflicts_count: number;
  };
  issues: Array<{
    type: string;
    severity: "ERROR" | "WARNING" | "INFO";
    entity_id: string;
    message: string;
  }>;
  ready_for_pilot: boolean;
}

